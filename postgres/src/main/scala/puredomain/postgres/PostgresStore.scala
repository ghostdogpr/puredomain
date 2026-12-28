package puredomain.postgres

import java.sql.SQLException
import javax.sql.DataSource

import scala.annotation.tailrec
import scala.concurrent.duration.{DurationLong, FiniteDuration}
import scala.util.{boundary, Failure, Random, Success, Try}
import scala.util.boundary.break
import scala.util.control.NonFatal

import com.augustnagro.magnum.{sql, DbCodec, DbCon, DbTx, Frag, SqlLiteral, Transactor}

import puredomain.postgres.internal.{AppTables, RowTable}
import puredomain.runtime.{CodecFailure, Json, Store, StoreFailure}
import puredomain.runtime.Store.*

/**
  * A [[Store]] that keeps everything in Postgres, so that the runtimes of several nodes can share it:
  * {{{
  * val store = PostgresStore(dataSource)
  * Using.resource(Runtime(Shop, store, BankPayments(bank)))(serve)
  * }}}
  * The application owns `dataSource`, such as a pool of connections, and closes it after its runtimes.
  */
final class PostgresStore private (transactor: Transactor, rows: SqlLiteral, tables: List[Table[?, ?]]) extends Store {
  import PostgresStore.{*, given}

  // For an operation that is a single statement, which then commits by itself in one round trip. A pool may turn
  // auto-commit off by default.
  private val single = transactor.withConnectionConfig(_.setAutoCommit(true))

  private val appTables = new AppTables(tables)(select)

  def get(keys: Set[Key]): Map[Key, Row] = attempt {
    if (keys.exists(key => appTables.isUsed(key.group))) readAtOnce(appTables.get(keys)) else single.connect(select(keys))
  }

  // Reads one snapshot, so that the versions are those of the rows of the application.
  private def readAtOnce[A](run: DbTx ?=> A): A = transactor.transact {
    sql"SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY".update.run(): Unit
    run
  }

  // Without this LIMIT, Postgres would plan to read the whole table while it is small, and keep this plan once it is large.
  private def select(using DbCon)(keys: Set[Key]): Map[Key, Row] =
    sql"""SELECT found.* FROM json_to_recordset(${Keys.encode(keys.toList)}::json) AS wanted ("group" text, id text)
          CROSS JOIN LATERAL (
            SELECT "group", id, version, text FROM $rows AS r WHERE r."group" = wanted."group" AND r.id = wanted.id LIMIT 1
          ) AS found""".query[(Key, Row)].run().toMap

  def list(group: String, after: Option[String], isReversed: Boolean, limit: Int): Vector[(String, Row)] = attempt {
    val (order, comes) = if (isReversed) (SqlLiteral("DESC"), SqlLiteral("<")) else (SqlLiteral("ASC"), SqlLiteral(">"))
    val rest           = after.fold(sql"")(after => sql"AND id $comes $after")
    val page           =
      sql"""SELECT id, version, text FROM $rows WHERE "group" = $group $rest ORDER BY id $order LIMIT $limit""".query[(String, Row)]
    if (appTables.isUsed(group)) readAtOnce(appTables.list(group, isStart = after.isEmpty)(page.run())) else single.connect(page.run())
  }

  def write(expect: Map[Key, Long], put: Map[Key, String], remove: Set[Key], schedule: Map[Key, Schedule]): Boolean = attempt {
    val texts              = appTables.refer(put)
    def isChange(key: Key) = put.contains(key) || schedule.contains(key) || remove.contains(key)
    // Every write locks its rows in the same order, so that two of them don't deadlock.
    val keys               = (expect.keySet ++ put.keySet ++ schedule.keySet).toList.sortBy(key => (key.group, key.id))
    val steps: List[Part]  = keys.map(key => Part.Step(stepOf(key, expect.get(key), texts.get(key), remove.contains(key), schedule.get(key))))
    // They wait for the other rows. In a single statement, they miss a row that another write inserts while this one waits
    // for a lock. The runtime then always expects the version of a row that this other write changes.
    val removals           = (remove -- expect.keySet).groupMap(_.group)(_.id).toList.map(Part.Removal(_, _))
    val parts              = steps ++ removals
    // A single statement can commit by itself if a conflict leaves nothing to roll back, which saves a round trip. This is
    // the case when it expects no version after its first change.
    val isAlone            = put.keys.forall(key => !appTables.isUsed(key.group)) && parts.size <= MostParts &&
      keys.dropWhile(!isChange(_)).drop(1).forall(!expect.contains(_))
    // The commit is included, since it checks the deferred constraints.
    try
      if (isAlone) single.connect(run(parts))
      else
        boundary(transactor.transact {
          val changes = appTables.changes(put)
          if (!parts.grouped(MostParts).forall(run)) break(false)
          changes.foreach(change => change)
          true
        })
    catch { case NonFatal(error) if hasState(error)(state => RefusalClasses(state.take(2))) => throw CodecFailure(error) }
  }

  // Runs `parts` in one statement. Returns false if a row doesn't have the expected version. Postgres can run them in any
  // order, so each step reads the one before it, which keeps the order of the locks.
  private def run(parts: List[Part])(using DbCon): Boolean = {
    def follows(i: Int) = if (i < 0) sql"true" else sql"EXISTS (SELECT FROM ${nameOf(i)})"
    val isDone          = follows(parts.lastIndexWhere(_.isInstanceOf[Part.Step]))
    parts.zipWithIndex
      .map {
        case (Part.Step(change), i)        => sql"${nameOf(i)} AS (${change(follows(i - 1))})"
        case (Part.Removal(group, ids), i) =>
          sql"""${nameOf(i)} AS (
          DELETE FROM $rows WHERE "group" = $group AND id = ANY (ARRAY(SELECT json_array_elements_text(${Texts.encode(
              ids.toList
            )}::json))) AND $isDone
        )"""
      }
      .reduceOption((before, next) => sql"$before, $next")
      .forall(parts => sql"WITH $parts SELECT CASE WHEN $isDone THEN true ELSE $SkipSync END".query[Boolean].run().contains(true))
  }

  // Changes the row of `key`, or only locks it, if it has the expected version. It returns a row if it is done. An upsert
  // would create a row again that another write has just removed, so it is only for a row with any version.
  private def stepOf(key: Key, expect: Option[Long], text: Option[String], isRemoved: Boolean, schedule: Option[Schedule])(follows: Frag): Frag = {
    val times                   = schedule.map(timesOf)
    val changes                 = (text.map(text => sql"version = r.version + 1, text = $text") ++ times.map(_.changes)).reduceOption((a, b) => sql"$a, $b")
    def where(version: Long)    = sql"""r."group" = ${key.group} AND r.id = ${key.id} AND r.version = $version AND $follows"""
    def insert(otherwise: Frag) =
      sql"""INSERT INTO $rows AS r ("group", id, version, text, due, ready)
            SELECT ${key.group}, ${key.id}, 1, ${text.getOrElse("")}, ${times.fold(Null)(_.due)}, ${times.fold(Null)(_.ready)}
            WHERE $follows ON CONFLICT ("group", id) DO $otherwise RETURNING 1"""
    (expect, changes) match {
      case (Some(0), _)                    => insert(sql"NOTHING")
      case (Some(version), _) if isRemoved => sql"DELETE FROM $rows AS r WHERE ${where(version)} RETURNING 1"
      case (Some(version), Some(changes))  => sql"UPDATE $rows AS r SET $changes WHERE ${where(version)} RETURNING 1"
      case (Some(version), None)           => sql"SELECT 1 FROM $rows AS r WHERE ${where(version)} FOR UPDATE"
      case (None, changes)                 => insert(sql"UPDATE SET ${changes.getOrElse(sql"version = r.version")}")
    }
  }

  // The times of a new row, and what changes in the times of another one. `least` and `greatest` ignore NULL.
  private def timesOf(schedule: Schedule): (due: Frag, ready: Frag, changes: Frag) = {
    def endOf(delay: FiniteDuration) = sql"$Now + ${delay.toMillis}"
    schedule match {
      case Schedule.Wake(delay)      =>
        val end = endOf(delay)
        (end, end, sql"due = least(r.due, $end), ready = greatest(least(r.ready, $end), r.held)")
      case Schedule.Set(Some(delay)) =>
        val end = endOf(delay)
        // Never ready before now, so that a row that is late again and again doesn't hold the others back.
        (end, sql"greatest($end, $Now)", sql"due = greatest(r.due, $end), held = NULL, ready = greatest(r.due, $end, $Now)")
      case Schedule.Set(None)        => (Null, Null, sql"due = NULL, held = NULL, ready = NULL")
      case Schedule.Hold(delay)      =>
        val end = endOf(delay)
        (Null, Null, sql"held = $end, ready = CASE WHEN r.due IS NOT NULL THEN greatest(r.due, $end) END")
    }
  }

  // Looks for the groups in a random order and stops once it has enough rows, so that each row is found in the end.
  // Looking for one group at a time lets the index skip the rows of the others. ARRAY makes Postgres run the subquery only
  // once, since it would lock other rows each time.
  def take(groups: Set[String], lease: FiniteDuration, limit: Int): Vector[(Key, Row)] = attempt {
    single.connect {
      sql"""UPDATE $rows SET held = $Now + ${lease.toMillis}, ready = $Now + ${lease.toMillis}, version = version + 1
            WHERE ctid = ANY (ARRAY(
              SELECT place FROM json_array_elements_text(${Texts.encode(Random.shuffle(groups.toList))}::json) AS groups (candidate)
              CROSS JOIN LATERAL (
                SELECT ctid AS place FROM $rows
                WHERE "group" = candidate AND ready <= $Now ORDER BY ready LIMIT $limit FOR UPDATE SKIP LOCKED
              ) AS first
              LIMIT $limit
            ))
            RETURNING "group", id, version, text""".query[(Key, Row)].run()
    }
  }

  def lag(groups: Set[String]): FiniteDuration = attempt {
    single.connect {
      sql"""SELECT greatest(0, $Now - min(due)) FROM json_array_elements_text(${Texts.encode(groups.toList)}::json) AS groups (candidate)
            CROSS JOIN LATERAL (
              SELECT due FROM $rows WHERE "group" = candidate AND due IS NOT NULL ORDER BY due LIMIT 1
            ) AS first""".query[Long].run().headOption.getOrElse(0L).millis
    }
  }
}

object PostgresStore {

  /**
    * A store whose table is in the database of `dataSource`. It creates it if it doesn't exist, and throws if it can't. It
    * blocks the calling thread, so wrap it in `ZIO.attemptBlocking` with ZIO.
    *
    * `rows` is the name of the table, used exactly as given, case included. Another name makes a new, empty table. To keep
    * the data of an application when the name changes, first stop its nodes, then rename the table and its indexes. Each
    * index has the name of the table followed by a suffix, such as `_ready`.
    *
    * `tables` are those of the application, for the aggregates and the views that it keeps in its own ones. What the
    * store has already saved as JSON moves there when it next changes. Stop the nodes that run without a table before
    * you add it, since they can't read what it holds.
    */
  def apply(dataSource: DataSource, rows: String = "puredomain_rows", tables: List[Table[?, ?]] = Nil): PostgresStore = {
    val transactor = Transactor(dataSource)
    val own        = RowTable(rows)
    def create()   = transactor.transact(own.create())
    // When several nodes create the table at the same time, all but one can fail. The second attempt finds the table.
    try create()
    catch { case NonFatal(_) => create() }
    new PostgresStore(transactor, own.rows, tables)
  }

  // A part of a write: a row that it changes or checks, or the rows of a group that it removes whatever their versions are.
  private enum Part {
    case Step(change: Frag => Frag)
    case Removal(group: String, ids: Set[String])
  }

  // The time of the database in milliseconds, so that the nodes agree on it. Unlike `clock_timestamp()`, it doesn't
  // change during a statement, so Postgres can look it up in an index.
  private val Now = sql"(extract(epoch FROM statement_timestamp()) * 1000)::bigint"

  private val Null = sql"NULL::bigint"

  // After a conflict, there is nothing to save, so the commit doesn't have to wait for the disk. This is false, and only
  // applies to the current transaction.
  private val SkipSync = sql"set_config('synchronous_commit', 'off', true) IS NULL"

  // How many parts a statement has at most. Postgres takes disproportionately longer with more of them.
  private val MostParts = 50

  private def nameOf(part: Int): SqlLiteral = SqlLiteral(s"part$part")

  // Passes several texts or keys to a query as one JSON array.
  private val Texts: Json[List[String]] = Json.derived
  private val Keys: Json[List[Key]]     = Json.derived

  private given DbCodec[Key] = DbCodec[(String, String)].biMap(Key(_, _), key => (key.group, key.id))

  private given DbCodec[Row] = DbCodec[(Long, String)].biMap(Row(_, _), row => (row.version, row.text))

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
