package puredomain.postgres

import java.sql.SQLException
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

import scala.annotation.tailrec
import scala.concurrent.duration.{Deadline, Duration, DurationInt, DurationLong, FiniteDuration}
import scala.util.{boundary, Failure, Random, Success, Try}
import scala.util.boundary.break
import scala.util.control.NonFatal

import com.augustnagro.magnum.{sql, DbCodec, DbCon, DbTx, Frag, SqlLiteral, Transactor}

import puredomain.postgres.internal.{Rows, Tables}
import puredomain.runtime.{CodecFailure, Formats, Json, Store, StoreFailure}
import puredomain.runtime.Store.*
import puredomain.runtime.internal.Hash

/**
  * A [[Store]] that keeps everything in Postgres, so that the runtimes of several nodes can share it:
  * {{{
  * val store = PostgresStore(dataSource)
  * Using.resource(Runtime(Shop, store, BankPayments(bank)))(serve)
  * }}}
  * The application owns `dataSource`, such as a pool of connections, and closes it after its runtimes.
  */
final class PostgresStore private (
  transactor: Transactor,
  tables: Tables,
  appTables: List[Table[?, ?]],
  appRows: Map[String, Rows[?, ?]],
  keepOutcomes: Option[FiniteDuration]
) extends Store {
  import PostgresStore.{*, given}

  // For an operation that is a single statement, which then commits by itself in one round trip. A pool may turn
  // auto-commit off by default.
  private val single = transactor.withConnectionConfig(_.setAutoCommit(true))

  private val nextRemoval = new AtomicReference(Deadline.now)

  def withFormats(formats: Formats[?, ?]): PostgresStore =
    new PostgresStore(transactor, tables, appTables, appTables.flatMap(Rows.find(_, formats)).toMap, keepOutcomes)

  def get(keys: Set[Key]): Map[Key, Value] = attempt {
    if (!keys.exists(key => appRows.contains(key.name))) single.connect(select(keys))
    else
      readAtOnce {
        val saved    = select(keys).map {
          case (key, value @ Value(_, Some(InTable), _)) =>
            key -> appRows.get(key.name).fold(value)(rows => value.copy(text = Some(rows.read(key.id))))
          case other                                     => other
        }
        val existing = for {
          key  <- keys -- saved.keySet
          rows <- appRows.get(key.name)
          text <- rows.readExisting(key.id)
        } yield key -> Value(0L, Some(text))
        saved ++ existing
      }
  }

  // Reads one snapshot, so that the versions are those of the rows of the application.
  private def readAtOnce[A](run: DbTx ?=> A): A = transactor.transact {
    sql"SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY".update.run(): Unit
    run
  }

  private def select(keys: Set[Key])(using DbCon): Map[Key, Value] =
    sql"""SELECT name, id, version, value, rank FROM ${tables.keys}
          WHERE place = ANY (ARRAY(SELECT json_array_elements_text(${Texts.encode(keys.toList.map(place))}::json))) AND version > 0"""
      .query[(Key, Value)]
      .run()
      .toMap

  def read(stream: Key, after: Long, limit: Int): Vector[Entry] = attempt {
    single.connect {
      sql"""SELECT position, entry FROM ${tables.entries}
            WHERE place = ${place(stream)} AND position > $after ORDER BY position LIMIT $limit""".query[Entry].run()
    }
  }

  // Reads a range of an index. The subqueries hide the values from the planner, which can otherwise expect so few keys
  // that it reads all of them and sorts them for each page.
  def list(name: String, group: Option[String], isReversed: Boolean, after: Option[String], limit: Int): Vector[Line] = attempt {
    val (column, at)   = group.fold((SqlLiteral("name"), name))(group => (SqlLiteral("group_place"), place(Key(name, group))))
    val (order, comes) = if (isReversed) (SqlLiteral("DESC"), SqlLiteral("<")) else (SqlLiteral("ASC"), SqlLiteral(">"))
    val rest           = after.fold(sql"rank IS NOT NULL")(after => sql"rank $comes (SELECT $after)")
    val lines          = sql"""SELECT id, rank, value FROM ${tables.keys}
          WHERE $column >= (SELECT $at) AND $column <= (SELECT $at) AND $rest
          ORDER BY $column $order, rank $order LIMIT (SELECT $limit)""".query[Line]
    appRows.get(name) match {
      case None       => single.connect(lines.run())
      case Some(rows) =>
        readAtOnce {
          lines.run().map(line => if (line.value.contains(InTable)) line.copy(value = Some(rows.read(line.id))) else line)
        }
    }
  }

  def ids(name: String): Vector[String] = appRows.get(name).fold(Vector.empty)(rows => attempt(single.connect(rows.ids)))

  def write(changes: Map[Key, Change], remove: Set[String]): Boolean = attempt {
    // Every write locks its keys in the same order, so that two of them don't deadlock.
    val keys          = changes.toList.sortBy((key, _) => (key.name, key.id))
    val rowChanges    = for {
      (key, change) <- keys
      rows          <- appRows.get(key.name)
      if change.put.nonEmpty || change.clear
    } yield (rows = rows, id = key.id, text = change.put)
    // A single statement can commit by itself if a conflict leaves nothing to roll back, which saves a round trip. This
    // is the case when no key that expects a version comes after one that changes. A trim doesn't count as a change
    // here, and a removal doesn't either, since they wait for the last key.
    //
    // In a single statement, a removal misses the keys that another write saves while this one waits for its locks. The
    // deletion of an instance needs them, and is never a single statement, since it changes the instance and then
    // expects the versions of its tasks.
    def later         = keys.dropWhile(_._2.copy(expect = None, trim = None) == Change()).drop(1)
    val commitsItself = rowChanges.isEmpty && keys.size + remove.size <= MostParts && later.forall(_._2.expect.isEmpty)
    if (commitsItself) single.connect(run(keys, remove))
    else
      // The commit is included, since it checks the deferred constraints.
      try
        boundary(transactor.transact {
          if (!keys.grouped(MostParts).forall(run(_))) break(false)
          remove.grouped(MostParts).foreach(run(Nil, _): Unit)
          rowChanges.foreach(change => change.text.fold(change.rows.delete(change.id))(change.rows.write(change.id, _)))
          true
        })
      catch { case NonFatal(error) if hasState(error)(state => RefusalClasses(state.take(2))) => throw CodecFailure(error) }
  }

  // Changes `keys` and removes those whose name is in `remove` in one statement. Returns false if one of `keys` doesn't
  // have the expected version.
  private def run(keys: List[(Key, Change)], remove: Set[String] = Set.empty)(using DbCon): Boolean = {
    val last     = upsertOf(keys.size - 1)
    val isDone   = if (keys.isEmpty) sql"true" else sql"EXISTS (SELECT FROM $last)"
    // Each one reads a range of the primary key.
    val removals = remove.toList.zipWithIndex.map { (name, i) =>
      sql"${SqlLiteral(s"removal$i")} AS (DELETE FROM ${tables.keys} WHERE $isDone AND place > ${prefix(name)} AND place < ${prefix(name) + "g"} AND name = $name)"
    }
    (keys.zipWithIndex.map { case ((key, change), i) => part(key, change, i, last) } ++ removals)
      .reduceOption((before, next) => sql"$before, $next")
      // RECURSIVE lets a part read one that comes after it.
      .forall(parts => sql"WITH RECURSIVE $parts SELECT CASE WHEN $isDone THEN true ELSE $SkipSync END".query[Boolean].run().contains(true))
  }

  // The part of a statement that changes `key`, the key number `i` of the statement, if this key and those before it
  // have the expected versions. `upsertOf(i)` then has the new version, and no row otherwise. It also locks the row of
  // the key, so that what it checks holds until the commit. Postgres can run the parts in any order, so each one reads
  // the one before it, which keeps the order of the locks.
  private def part(key: Key, change: Change, i: Int, last: SqlLiteral): Frag = {
    val at      = place(key)
    val times   = timesOf(change.wake)
    val delay   = times.delay.map(_.toMillis)
    val expiry  = keepOutcomes.filter(_ => change.isTemporary).map(_.toMillis)
    val value   = change.put.map(text => if (appRows.contains(key.name)) InTable else text)
    val group   = change.rank.flatMap(_.group).map(group => place(Key(key.name, group)))
    val follows = if (i == 0) sql"" else sql" AND EXISTS (SELECT FROM ${upsertOf(i - 1)})"
    // A key without a row has the version 0.
    val upsert  = sql"""INSERT INTO ${tables.keys} AS keys (place, name, id, version, value, wake, due, expiry, rank, group_place)
          SELECT $at, ${key.name}, ${key.id}, ${change.put.size + (if (change.clear) 1 else 0) + change.append.size}, $value,
            $Now + $delay, $Now + $delay, $Now + $expiry, ${change.rank.map(_.text)}, $group
          WHERE (${change.expect.forall(_ == 0)} OR EXISTS (SELECT FROM ${tables.keys} WHERE place = $at))$follows
          ON CONFLICT (place) DO UPDATE SET
            version = keys.version + EXCLUDED.version,
            value = ${if (change.clear) sql"NULL" else sql"coalesce(EXCLUDED.value, keys.value)"},
            wake = ${times.wake},
            due = ${times.due},
            rank = least(keys.rank, EXCLUDED.rank),
            group_place = coalesce(keys.group_place, EXCLUDED.group_place)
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

  // What to do with the two times of a key. Both are set to the end of `delay` if the key has no row, and `wake` and `due`
  // are their new values otherwise.
  private def timesOf(wake: Option[Wake]): (delay: Option[FiniteDuration], wake: Frag, due: Frag) = wake match {
    case None                       => (None, sql"keys.wake", sql"keys.due")
    case Some(Wake.Start)           => (Some(Duration.Zero), sql"coalesce(keys.wake, EXCLUDED.wake)", sql"coalesce(keys.due, EXCLUDED.due)")
    // `least` ignores NULL.
    case Some(Wake.Advance(delay))  => (Some(delay), sql"least(keys.wake, EXCLUDED.wake)", sql"least(keys.due, EXCLUDED.due)")
    case Some(Wake.Set(delay))      =>
      val due = delay.fold(sql"NULL")(delay => sql"greatest(coalesce(keys.due, $Now), $Now + ${delay.toMillis})")
      (delay.map(_.max(Duration.Zero)), sql"EXCLUDED.wake", due)
    case Some(Wake.Postpone(delay)) => (Some(delay), sql"EXCLUDED.wake", sql"coalesce(keys.due, EXCLUDED.due)")
  }

  // Looks for the names in a random order and stops once it has enough keys, so that each key is found in the end.
  // Looking for one name at a time lets the index skip the keys of the others. ARRAY makes Postgres run the subquery only
  // once, since it would lock other keys each time.
  def take(names: Set[String], lease: FiniteDuration, limit: Int): Vector[Claim] = attempt {
    removeOld()
    single.connect {
      sql"""UPDATE ${tables.keys} SET wake = $Now + ${lease.toMillis}, version = version + 1
            WHERE place = ANY (ARRAY(
              SELECT place FROM json_array_elements_text(${Texts.encode(Random.shuffle(names.toList))}::json) AS names (candidate)
              CROSS JOIN LATERAL (
                SELECT place FROM ${tables.keys}
                WHERE name = candidate AND wake <= $Now ORDER BY wake LIMIT $limit FOR UPDATE SKIP LOCKED
              ) AS first
              LIMIT $limit
            ))
            RETURNING name, id, version, value, rank""".query[(Key, Value)].run().map(Claim(_, _))
    }
  }

  // Reads the first entry of the index for each name. `min` and `greatest` ignore NULL.
  def lag(names: Set[String]): FiniteDuration = attempt {
    single.connect {
      sql"""SELECT greatest(0, $Now - min(due)) FROM json_array_elements_text(${Texts.encode(names.toList)}::json) AS names (candidate)
            CROSS JOIN LATERAL (
              SELECT due FROM ${tables.keys} WHERE name = candidate AND due IS NOT NULL ORDER BY due LIMIT 1
            ) AS first""".query[Long].run().headOption.getOrElse(0L).millis
    }
  }

  // Removes the old outcomes once a minute, or again at once if there may be others. It sets the next time first, so that
  // the takes go on until then if it fails.
  private def removeOld(): Unit = {
    val next = nextRemoval.get
    if (keepOutcomes.nonEmpty && next.isOverdue() && nextRemoval.compareAndSet(next, 1.minute.fromNow)) {
      val count = single.connect {
        sql"""DELETE FROM ${tables.keys} WHERE place = ANY (ARRAY(
                SELECT place FROM ${tables.keys} WHERE expiry <= $Now ORDER BY expiry LIMIT $MostOutcomes FOR UPDATE SKIP LOCKED
              ))""".update.run()
      }
      if (count == MostOutcomes) nextRemoval.set(next)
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
    * the tables and the indexes. Each index has the name of the `keys` table followed by a suffix, such as `_wake`.
    *
    * `tables` are those of the application, for the aggregates and the views that it keeps in its own ones. What the
    * store has already saved as JSON moves there when it next changes. Stop the nodes that run without a table before
    * you add it, since they can't read what it holds.
    *
    * `keepOutcomes` is how long the outcomes of the commands that the application sends with an id are kept, or
    * `Duration.Inf` to never remove them.
    */
  def apply(
    dataSource: DataSource,
    keys: String = "puredomain_keys",
    entries: String = "puredomain_stream_entries",
    tables: List[Table[?, ?]] = Nil,
    keepOutcomes: Duration = 7.days
  ): PostgresStore = {
    val transactor = Transactor(dataSource)
    val own        = Tables(keys, entries)
    def create()   = transactor.transact(own.create())
    // When several nodes create the tables at the same time, all but one can fail. The second attempt finds the tables.
    try create()
    catch { case NonFatal(_) => create() }
    val keep       = Some(keepOutcomes).collect { case duration: FiniteDuration => duration }
    new PostgresStore(transactor, own, tables, Map.empty, keep)
  }

  // The time of the database in milliseconds, so that the nodes agree on it. Unlike `clock_timestamp()`, it doesn't
  // change during a statement, so Postgres can look it up in an index.
  private val Now = sql"(extract(epoch FROM statement_timestamp()) * 1000)::bigint"

  // After a conflict, there is nothing to save, so the commit doesn't have to wait for the disk. This is false, and only
  // applies to the current transaction.
  private val SkipSync = sql"set_config('synchronous_commit', 'off', true) IS NULL"

  // How many keys a statement changes at most. Postgres takes disproportionately longer with more of them.
  private val MostParts = 50

  private val MostOutcomes = 1000

  // The value of a key whose value is in a table of the application. It isn't JSON, so a node that doesn't know this
  // table fails to decode it instead of using the initial state.
  private val InTable = "in a table of the application"

  private def upsertOf(i: Int): SqlLiteral = SqlLiteral(s"upsert$i")

  // Passes several texts to a query as one JSON array.
  private val Texts: Json[List[String]] = Json.derived

  private given DbCodec[Key] = DbCodec[(String, String)].biMap(Key(_, _), key => (key.name, key.id))

  private given DbCodec[Value] =
    DbCodec[(Long, Option[String], Option[String])].biMap(Value(_, _, _), value => (value.version, value.text, value.rank))

  private given DbCodec[Line] = DbCodec[(String, String, Option[String])].biMap(Line(_, _, _), line => (line.id, line.rank, line.value))

  private given DbCodec[Entry] = DbCodec[(Long, String)].biMap(Entry(_, _), entry => (entry.position, entry.text))

  // A hash of the key, since Postgres can't index a text as long as an id can be. Other indexes have the names, but only
  // those of keys with a wake time or a rank, which are short. It starts with a hash of the name, so that a write that
  // removes the keys with a name reads a range of the index.
  private def place(key: Key): String = prefix(key.name) + Hash(Texts.encode(List(key.name, key.id)))

  // Two names can have the same one.
  private def prefix(name: String): String = Hash(name).take(8)

  // The errors with which Postgres stops a transaction because of another one. Nothing is written then. The order of
  // the writes prevents them at READ COMMITTED, but a database or a pool can use a stricter isolation level by default,
  // and the tables of the application can cause others.
  private val StopCodes = Set("40001", "40P01")

  // The classes of the errors with which Postgres refuses a row for good: data exceptions and broken constraints.
  private val RefusalClasses = Set("22", "23")

  // Runs `operation` again each time that Postgres stops it because of another transaction.
  @tailrec private def attempt[A](operation: => A): A =
    Try(operation) match {
      case Success(a)                                   => a
      case Failure(error: CodecFailure)                 => throw error
      case Failure(error) if hasState(error)(StopCodes) => attempt(operation)
      case Failure(error)                               => throw StoreFailure(error)
    }

  private def hasState(error: Throwable)(matches: String => Boolean): Boolean = error match {
    case cause: SQLException if Option(cause.getSQLState).exists(matches) => true
    case _                                                                => Option(error.getCause).exists(hasState(_)(matches))
  }
}
