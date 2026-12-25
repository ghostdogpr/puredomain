package puredomain.postgres

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.sql.SQLException
import java.util.HexFormat
import javax.sql.DataSource

import scala.annotation.tailrec
import scala.concurrent.duration.{Duration, FiniteDuration}
import scala.util.{boundary, Failure, Random, Success, Try}
import scala.util.boundary.break
import scala.util.control.NonFatal

import com.augustnagro.magnum.{sql, DbCodec, DbCon, Frag, SqlLiteral, Transactor}

import puredomain.postgres.internal.Tables
import puredomain.runtime.{Json, Store, StoreFailure}
import puredomain.runtime.Store.*

/**
  * A [[Store]] that keeps everything in Postgres, so that the runtimes of several nodes can share it:
  * {{{
  * val store = PostgresStore(dataSource)
  * Using.resource(Runtime(Shop, store, BankPayments(bank)))(serve)
  * }}}
  * The application owns `dataSource`, such as a pool of connections, and closes it after its runtimes.
  */
final class PostgresStore private (transactor: Transactor, tables: Tables) extends Store {
  import PostgresStore.{*, given}

  // For an operation that is a single statement, which then commits by itself in one round trip. A pool may turn
  // auto-commit off by default.
  private val single = transactor.withConnectionConfig(_.setAutoCommit(true))

  def get(keys: Set[Key]): Map[Key, Value] = attempt {
    single.connect {
      sql"""SELECT name, id, version, value FROM ${tables.keys}
            WHERE place = ANY (ARRAY(SELECT json_array_elements_text(${Texts.encode(keys.toList.map(place))}::json))) AND version > 0"""
        .query[(Key, Value)]
        .run()
        .toMap
    }
  }

  def read(stream: Key, after: Long, limit: Int): Vector[Entry] = attempt {
    single.connect {
      sql"""SELECT position, entry FROM ${tables.entries}
            WHERE place = ${place(stream)} AND position > $after ORDER BY position LIMIT $limit""".query[Entry].run()
    }
  }

  def write(changes: Map[Key, Change]): Boolean = attempt {
    // Every write locks its keys in the same order, so that two of them don't deadlock.
    val keys          = changes.toList.sortBy((key, _) => (key.name, key.id))
    val statements    = keys.grouped(MostParts).toList
    // A single statement can commit by itself if a conflict leaves nothing to roll back, which saves a round trip. This
    // is the case when no key that expects a version comes after one that changes. A trim doesn't count as a change
    // here, since it waits for the last key.
    val commitsItself = statements.size <= 1 && keys.dropWhile(_._2.copy(expect = None, trim = None) == Change()).drop(1).forall(_._2.expect.isEmpty)
    if (commitsItself) single.connect(statements.forall(run)) else boundary(transactor.transact(statements.forall(run) || break(false)))
  }

  // Changes `keys` in one statement. Returns false if one of them doesn't have the expected version.
  private def run(keys: List[(Key, Change)])(using DbCon): Boolean = {
    val last = upsertOf(keys.size - 1)
    keys.zipWithIndex
      .map { case ((key, change), i) => part(key, change, i, last) }
      .reduceOption((before, next) => sql"$before, $next")
      // RECURSIVE lets a part read one that comes after it.
      .forall(parts => sql"WITH RECURSIVE $parts SELECT version FROM $last".query[Long].run().nonEmpty)
  }

  // The part of a statement that changes `key`, the key number `i` of the statement, if this key and those before it
  // have the expected versions. `upsertOf(i)` then has the new version, and no row otherwise. It also locks the row of
  // the key, so that what it checks holds until the commit. Postgres can run the parts in any order, so each one reads
  // the one before it, which keeps the order of the locks.
  private def part(key: Key, change: Change, i: Int, last: SqlLiteral): Frag = {
    val at      = place(key)
    val wake    = change.wake match {
      case None                      => (delay = None, time = sql"keys.wake")
      case Some(Wake.Start)          => (delay = Some(Duration.Zero), time = sql"coalesce(keys.wake, EXCLUDED.wake)")
      // `least` ignores NULL.
      case Some(Wake.Advance(delay)) => (delay = Some(delay), time = sql"least(keys.wake, EXCLUDED.wake)")
      case Some(Wake.Set(delay))     => (delay = delay, time = sql"EXCLUDED.wake")
    }
    val follows = if (i == 0) sql"" else sql" AND EXISTS (SELECT FROM ${upsertOf(i - 1)})"
    // A key without a row has the version 0.
    val upsert  = sql"""INSERT INTO ${tables.keys} AS keys (place, name, id, version, value, wake)
          SELECT $at, ${key.name}, ${key.id}, ${change.put.size + change.append.size}, ${change.put},
            $Now + ${wake.delay.map(_.toMillis)}
          WHERE (${change.expect.forall(_ == 0)} OR EXISTS (SELECT FROM ${tables.keys} WHERE place = $at))$follows
          ON CONFLICT (place) DO UPDATE SET
            version = keys.version + EXCLUDED.version,
            value = coalesce(EXCLUDED.value, keys.value),
            wake = ${wake.time}
          WHERE keys.version = coalesce(${change.expect}, keys.version)
          RETURNING version"""
    // The entries change in the same statement, which saves a round trip. An insert does nothing if the upsert of its
    // key conflicts, and a delete does nothing if any key conflicts. Neither sees what the other does, so an entry that
    // would be trimmed at once isn't inserted.
    val insert  =
      if (change.append.isEmpty) sql""
      else
        sql""", ${SqlLiteral(s"insert$i")} AS (
            INSERT INTO ${tables.entries} (place, position, entry)
            SELECT $at, version - ${change.append.size} + n, entry
            FROM ${upsertOf(i)}, json_array_elements_text(${Texts.encode(change.append.toList)}::json) WITH ORDINALITY AS entries (entry, n)
            WHERE version - ${change.append.size} + n > ${change.trim.getOrElse(0L)}
          )"""
    val delete  = change.trim.fold(sql"") { position =>
      sql""", ${SqlLiteral(s"delete$i")} AS (DELETE FROM ${tables.entries} USING $last WHERE place = $at AND position <= $position)"""
    }
    sql"${upsertOf(i)} AS ($upsert)$insert$delete"
  }

  // Looks for the names in a random order and stops at the first one that has a key to take, so that each key is found
  // in the end. Looking for one name at a time lets the index skip the keys of the others.
  def take(names: Set[String], lease: FiniteDuration): Option[Claim] = attempt {
    single.connect {
      sql"""UPDATE ${tables.keys} SET wake = $Now + ${lease.toMillis}, version = version + 1
            WHERE place = (
              SELECT place FROM json_array_elements_text(${Texts.encode(Random.shuffle(names.toList))}::json) AS names (candidate)
              CROSS JOIN LATERAL (
                SELECT place FROM ${tables.keys}
                WHERE name = candidate AND wake <= $Now ORDER BY wake LIMIT 1 FOR UPDATE SKIP LOCKED
              ) AS first
              LIMIT 1
            )
            RETURNING name, id, version, value""".query[(Key, Value)].run().headOption.map(Claim(_, _))
    }
  }
}

object PostgresStore {

  /**
    * A store whose tables are in the database of `dataSource`. It creates them if they don't exist, and throws if it
    * can't. It blocks the calling thread, so wrap it in `ZIO.attemptBlocking` with ZIO.
    *
    * `keys` and `entries` are the names of the two tables, used exactly as given, case included. Other names make new,
    * empty tables. To keep the data of an application when its names change, first stop its nodes, then rename
    * the tables and the index, which has the name of the `keys` table with `_wake` added.
    */
  def apply(dataSource: DataSource, keys: String = "puredomain_keys", entries: String = "puredomain_stream_entries"): PostgresStore = {
    val transactor = Transactor(dataSource)
    val tables     = Tables(keys, entries)
    def create()   = transactor.transact(tables.create())
    // When several nodes create the tables at the same time, all but one can fail. The second attempt finds the tables.
    try create()
    catch { case NonFatal(_) => create() }
    new PostgresStore(transactor, tables)
  }

  // The time of the database in milliseconds, so that the nodes agree on it. Unlike `clock_timestamp()`, it doesn't
  // change during a statement, so Postgres can look it up in an index.
  private val Now = sql"(extract(epoch FROM statement_timestamp()) * 1000)::bigint"

  // How many keys a statement changes at most. Postgres takes disproportionately longer with more of them.
  private val MostParts = 50

  private def upsertOf(i: Int): SqlLiteral = SqlLiteral(s"upsert$i")

  // Passes several texts to a query as one JSON array.
  private val Texts: Json[List[String]] = Json.derived

  private given DbCodec[Key] = DbCodec[(String, String)].biMap(Key(_, _), key => (key.name, key.id))

  private given DbCodec[Value] = DbCodec[(Long, Option[String])].biMap(Value(_, _), value => (value.version, value.text))

  private given DbCodec[Entry] = DbCodec[(Long, String)].biMap(Entry(_, _), entry => (entry.position, entry.text))

  // A hash of the key, since Postgres can't index a text as long as an id can be. The index of `take` has the names,
  // but those of the tasks are short.
  private def place(key: Key): String =
    HexFormat
      .of()
      .formatHex(
        MessageDigest.getInstance("SHA-256").digest(Texts.encode(List(key.name, key.id)).getBytes(UTF_8))
      )

  // The errors with which Postgres stops a transaction because of another one. Nothing is written then. The order of
  // the writes prevents them at READ COMMITTED, but a database or a pool can use a stricter isolation level by default.
  private val StopCodes = Set("40001", "40P01")

  // Runs `operation` again each time that Postgres stops it because of another transaction.
  @tailrec private def attempt[A](operation: => A): A =
    Try(operation) match {
      case Success(a)                            => a
      case Failure(error) if isConcurrent(error) => attempt(operation)
      case Failure(error)                        => throw StoreFailure(error)
    }

  private def isConcurrent(error: Throwable): Boolean = error match {
    case cause: SQLException if StopCodes.contains(cause.getSQLState) => true
    case _                                                            => Option(error.getCause).exists(isConcurrent)
  }
}
