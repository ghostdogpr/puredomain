package crucible.postgres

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

import crucible.postgres.internal.Tables
import crucible.runtime.{Json, Store, StoreFailure}
import crucible.runtime.Store.*

/**
  * A [[Store]] that keeps everything in Postgres, as JSON texts, so that the runtimes of several nodes can share it:
  * {{{
  * val store = PostgresStore(dataSource)
  * Using.resource(Runtime(Shop, store, BankPayments(bank)))(serve)
  * }}}
  * The application owns `dataSource`, such as a pool of connections, and closes it after its runtimes.
  */
final class PostgresStore private (transactor: Transactor) extends Store {
  import PostgresStore.{*, given}

  // For an operation that is one statement, which then commits by itself and takes one round trip. The connections of a pool may not
  // do so by themselves.
  private val single = transactor.withConnectionConfig(_.setAutoCommit(true))

  def get(partition: Partition, keys: Set[Key]): Map[Key, Value] = attempt {
    // An array, so that Postgres looks up each key in the index instead of reading all those of the partition.
    single.connect {
      sql"""SELECT key, version, value FROM crucible_keys
            WHERE place = ANY (ARRAY(SELECT json_array_elements_text(${Texts.encode(keys.toList.map(place(partition, _)))}::json)))
              AND value IS NOT NULL"""
        .query[(Key, Value)]
        .run()
        .toMap
    }
  }

  def read(partition: Partition, stream: Key, after: Long, limit: Int): Vector[Entry] = attempt {
    single.connect {
      sql"""SELECT position, entry FROM crucible_stream_entries
            WHERE place = ${place(partition, stream)} AND position > $after ORDER BY position LIMIT $limit""".query[Entry].run()
    }
  }

  def write(partition: Partition, changes: Map[Key, Change]): Boolean = attempt {
    // Every write goes through the keys in the same order, so that they don't deadlock.
    val keys          = changes.toList.sortBy[String](_._1)
    val last          = upsertOf(keys.size - 1)
    // Only a key that expects a version can conflict. When none follows a key that changes, a conflict leaves nothing to roll back, so
    // the statement commits by itself, which saves a round trip. What it trims doesn't count, since that waits for the last key.
    val commitsItself = keys.dropWhile(_._2.copy(expect = None, trim = None) == Change()).drop(1).forall(_._2.expect.isEmpty)
    keys.zipWithIndex
      .map { case ((key, change), i) => part(partition, key, change, i, last) }
      .reduceOption((before, next) => sql"$before, $next")
      .forall { parts =>
        // RECURSIVE lets a part read a later one.
        def run()(using DbCon): Boolean = sql"WITH RECURSIVE $parts SELECT version FROM $last".query[Long].run().nonEmpty
        if (commitsItself) single.connect(run()) else boundary(transactor.transact(run() || break(false)))
      }
  }

  // The part of a statement that changes `key`, the key `i` of a write, if it has the expected version and the keys before it had
  // theirs. `upsertOf(i)` is then its new version, and nothing otherwise. It also locks the row of the key, or the one that it inserts, so
  // that what it checks holds until the commit. Postgres runs the parts in any order, so each reads the one before it, which keeps the
  // order of the locks.
  private def part(partition: Partition, key: Key, change: Change, i: Int, last: SqlLiteral): Frag = {
    val at      = place(partition, key)
    // The delay of the next wake time, and how this time joins the one that the key has.
    val wake    = change.wake match {
      case None                      => (delay = None, time = sql"crucible_keys.wake")
      case Some(Wake.Start)          => (delay = Some(Duration.Zero), time = sql"coalesce(crucible_keys.wake, EXCLUDED.wake)")
      // `least` ignores NULL.
      case Some(Wake.Advance(delay)) => (delay = Some(delay), time = sql"least(crucible_keys.wake, EXCLUDED.wake)")
      case Some(Wake.Set(delay))     => (delay = delay, time = sql"EXCLUDED.wake")
    }
    val follows = if (i == 0) sql"" else sql" AND EXISTS (SELECT FROM ${upsertOf(i - 1)})"
    // A key without a row has the version 0.
    val upsert  = sql"""INSERT INTO crucible_keys (place, name, id, key, version, value, wake)
          SELECT $at, ${partition.name}, ${partition.id}, $key, ${change.put.size + change.append.size}, ${change.put},
            $Now + ${wake.delay.map(_.toMillis)}
          WHERE (${change.expect.forall(_ == 0)} OR EXISTS (SELECT FROM crucible_keys WHERE place = $at))$follows
          ON CONFLICT (place) DO UPDATE SET
            version = crucible_keys.version + EXCLUDED.version,
            value = coalesce(EXCLUDED.value, crucible_keys.value),
            wake = ${wake.time}
          WHERE crucible_keys.version = coalesce(${change.expect}, crucible_keys.version)
          RETURNING version"""
    // The entries change in the same statement, which saves a round trip. Both read that of an upsert, so they do nothing when it conflicts,
    // and come after the lock of the key. Neither sees what the other does, so an entry that is trimmed at once isn't added.
    val insert  =
      if (change.append.isEmpty) sql""
      else
        sql""", ${SqlLiteral(s"insert$i")} AS (
            INSERT INTO crucible_stream_entries (place, position, entry)
            SELECT $at, version - ${change.append.size} + n, entry
            FROM ${upsertOf(i)}, json_array_elements_text(${Texts.encode(change.append.toList)}::json) WITH ORDINALITY AS entries (entry, n)
            WHERE version - ${change.append.size} + n > ${change.trim.getOrElse(0L)}
          )"""
    val delete  = change.trim.fold(sql"") { position =>
      sql""", ${SqlLiteral(s"delete$i")} AS (DELETE FROM crucible_stream_entries USING $last WHERE place = $at AND position <= $position)"""
    }
    sql"${upsertOf(i)} AS ($upsert)$insert$delete"
  }

  // It looks for the keys in another order each time and stops at the first one that it can take, so that each is found in the
  // end. The index finds what one key has to give without reading what the others have, even if nothing takes those.
  def take(keys: Set[Key], lease: FiniteDuration): Option[Claim] = attempt {
    single.connect {
      sql"""UPDATE crucible_keys SET wake = $Now + ${lease.toMillis}, version = version + 1
            WHERE place = (
              SELECT place FROM json_array_elements_text(${Texts.encode(Random.shuffle(keys.toList))}::json) AS keys (candidate)
              CROSS JOIN LATERAL (
                SELECT place FROM crucible_keys
                WHERE key = candidate AND wake <= $Now ORDER BY wake LIMIT 1 FOR UPDATE SKIP LOCKED
              ) AS first
              LIMIT 1
            )
            RETURNING name, id, key, version, value""".query[(Partition, Key, Long, Option[String])].run().headOption.map(Claim(_, _, _, _))
    }
  }
}

object PostgresStore {

  /**
    * The store whose tables are in the database of `dataSource`. It creates them unless they exist, and throws if it can't.
    * It blocks the calling thread, so wrap it in `ZIO.attemptBlocking` on ZIO.
    */
  def apply(dataSource: DataSource): PostgresStore = {
    val transactor = Transactor(dataSource)
    def create()   = transactor.transact(Tables.create())
    // When several nodes create the tables at the same time, all but one fail once they exist.
    try create()
    catch { case NonFatal(_) => create() }
    new PostgresStore(transactor)
  }

  // The time of the database, in milliseconds, so that nodes agree on it. It is that of the start of the statement, which
  // Postgres can look up in an index, unlike `clock_timestamp()`.
  private val Now = sql"(extract(epoch FROM statement_timestamp()) * 1000)::bigint"

  private def upsertOf(i: Int): SqlLiteral = SqlLiteral(s"upsert$i")

  // Several texts as one, a JSON array, as Postgres takes them in a query.
  private val Texts: Json[List[String]] = Json.derived

  private given DbCodec[Key] = DbCodec[String].biMap(Key(_), identity)

  private given DbCodec[Value] = DbCodec[(Long, String)].biMap(Value(_, _), value => (value.version, value.text))

  private given DbCodec[Partition] = DbCodec[(String, String)].biMap(Partition(_, _), partition => (partition.name, partition.id))

  private given DbCodec[Entry] = DbCodec[(Long, String)].biMap(Entry(_, _), entry => (entry.position, entry.text))

  // Where `key` of `partition` is in the tables: the hash of its names, since Postgres refuses to index a text as long as an id or a
  // key can be.
  private def place(partition: Partition, key: Key): String =
    HexFormat
      .of()
      .formatHex(
        MessageDigest.getInstance("SHA-256").digest(Texts.encode(List(partition.name, partition.id, key)).getBytes(UTF_8))
      )

  // Errors that Postgres stops a transaction with because of another one at the same time, which leaves nothing written. The order
  // of the writes prevents them at READ COMMITTED, but a database or a pool can default to a stricter isolation level.
  private val StopCodes = Set("40001", "40P01")

  // Does `operation`, again each time that Postgres stops it because of another one.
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
