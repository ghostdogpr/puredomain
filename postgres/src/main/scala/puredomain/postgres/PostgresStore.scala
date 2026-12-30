package puredomain.postgres

import java.sql.SQLException
import javax.sql.DataSource

import scala.annotation.tailrec
import scala.concurrent.duration.{DurationLong, FiniteDuration}
import scala.util.{boundary, Failure, Random, Success, Try}
import scala.util.boundary.break
import scala.util.control.NonFatal

import com.augustnagro.magnum.{sql, DbCodec, DbCon, DbTx, Frag, SqlLiteral, Transactor}

import puredomain.postgres.internal.{AppTables, PooledDataSource, RowTable}
import puredomain.runtime.{CodecFailure, Json, Store, StoreFailure}
import puredomain.runtime.Store.*

/**
  * A PostgreSQL `Store` that multiple nodes can share. The application closes the data source after its runtimes.
  */
final class PostgresStore private (transactor: Transactor, rows: SqlLiteral, tables: List[Table[?, ?]]) extends Store {
  import PostgresStore.{*, given}

  // Pools can disable auto-commit. Enable it for single statements to save a round trip.
  private val single = transactor.withConnectionConfig(_.setAutoCommit(true))

  private val appTables = new AppTables(tables)(select)

  def get(keys: Set[Key]): Map[Key, Row] = attempt {
    if (keys.exists(key => appTables.isUsed(key.group))) readAtOnce(appTables.get(keys)) else single.connect(select(keys))
  }

  // The store's versions and the application rows must come from the same snapshot.
  private def readAtOnce[A](run: DbTx ?=> A): A = transactor.transact {
    sql"SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY".update.run(): Unit
    run
  }

  // LIMIT prevents Postgres from reusing a full scan plan chosen while the table was small.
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
    // A consistent lock order prevents deadlocks.
    val keys               = (expect.keySet ++ put.keySet ++ schedule.keySet).toList.sortBy(key => (key.group, key.id))
    // A delete can miss a concurrent insert while waiting for a lock. The runtime also checks a version changed by
    // that insert.
    val removals           = (remove -- expect.keySet).groupMap(_.group)(_.id).toList.map(Part.Removal(_, _))
    // Auto-commit is safe only if a conflict leaves nothing to undo. Lock earlier rows and defer changes until the
    // final version check.
    val checks             = keys.take(keys.lastIndexWhere(expect.contains))
    val isAlone            = put.keys.forall(key => !appTables.isUsed(key.group)) &&
      keys.size + checks.count(isChange) + removals.size <= MostParts && checks.forall(expect.get(_).exists(_ > 0))
    val locks: List[Key]   = if (isAlone) checks else Nil
    def change(key: Key)   = Part.Step(stepOf(key, expect.get(key), texts.get(key), remove.contains(key), schedule.get(key)))
    val parts: List[Part]  =
      locks.map(key => Part.Step(stepOf(key, expect.get(key), None, isRemoved = false, None))) ++
        (keys.drop(locks.size) ++ locks.filter(isChange)).map(change) ++ removals
    // Deferred constraints can fail at commit.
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

  // Each step depends on the previous one so Postgres acquires locks in order.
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

  // An upsert could recreate a concurrently deleted row, so only use it without a version check.
  private def stepOf(key: Key, expect: Option[Long], text: Option[String], isRemoved: Boolean, schedule: Option[Schedule])(follows: Frag): Frag = {
    val times                   = schedule.map(timesOf)
    val changes                 = (text.map(text => sql"version = r.version + 1, text = $text") ++ times.map(_.changes)).reduceOption((a, b) => sql"$a, $b")
    def where(version: Long)    = sql"""r."group" = ${key.group} AND r.id = ${key.id} AND r.version = $version AND $follows"""
    def insert(otherwise: Frag) =
      sql"""INSERT INTO $rows AS r ("group", id, version, text, due, held)
            SELECT ${key.group}, ${key.id}, 1, ${text.getOrElse("")}, ${times.fold(Null)(_.due)}, ${times.fold(Null)(_.held)}
            WHERE $follows ON CONFLICT ("group", id) DO $otherwise RETURNING 1"""
    (expect, changes) match {
      case (Some(0), _)                    => insert(sql"NOTHING")
      case (Some(version), _) if isRemoved => sql"DELETE FROM $rows AS r WHERE ${where(version)} RETURNING 1"
      case (Some(version), Some(changes))  => sql"UPDATE $rows AS r SET $changes WHERE ${where(version)} RETURNING 1"
      case (Some(version), None)           => sql"SELECT 1 FROM $rows AS r WHERE ${where(version)} FOR UPDATE"
      case (None, changes)                 => insert(sql"UPDATE SET ${changes.getOrElse(sql"version = r.version")}")
    }
  }

  // Postgres ignores NULL arguments to least and greatest.
  private def timesOf(schedule: Schedule): (due: Frag, held: Frag, changes: Frag) = {
    def endOf(delay: FiniteDuration) = sql"$Now + ${delay.toMillis}"
    schedule match {
      case Schedule.Wake(delay)      => (endOf(delay), Null, sql"due = least(r.due, ${endOf(delay)})")
      // Reset the hold to now so a repeatedly overdue row goes behind other ready rows.
      case Schedule.Set(Some(delay)) => (endOf(delay), Now, sql"due = greatest(r.due, ${endOf(delay)}), held = $Now")
      case Schedule.Set(None)        => (Null, Null, sql"due = NULL, held = NULL")
      case Schedule.Hold(delay)      => (Null, endOf(delay), sql"held = ${endOf(delay)}")
    }
  }

  // Shuffling prevents starvation. Scanning one group at a time uses the index. MATERIALIZED runs the locking subquery
  // once so it cannot lock extra rows on a second evaluation. A ctid is only unique within one partition.
  def take(groups: Set[String], lease: FiniteDuration, limit: Int): Vector[(Key, Row)] = attempt {
    single.connect {
      sql"""WITH first AS MATERIALIZED (
              SELECT found.* FROM json_array_elements_text(${Texts.encode(Random.shuffle(groups.toList))}::json) AS groups (candidate)
              CROSS JOIN LATERAL (
                SELECT tableoid AS part, ctid AS place FROM $rows
                WHERE "group" = candidate AND ready <= $Now ORDER BY ready LIMIT $limit FOR UPDATE SKIP LOCKED
              ) AS found
              LIMIT $limit
            )
            UPDATE $rows AS r SET held = $Now + ${lease.toMillis}, version = r.version + 1
            FROM first WHERE r.tableoid = first.part AND r.ctid = first.place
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
    * Opens the case-sensitive table `rows`, creating it if missing. This call blocks. Changing `rows` does not
    * migrate data.
    *
    * Use `tables` to store aggregate states or view entries in application tables. Stop nodes that lack the mapping
    * first. Existing JSON values move to the mapped table on their next update.
    */
  def apply(dataSource: DataSource, rows: String = "puredomain_rows", tables: List[Table[?, ?]] = Nil): PostgresStore = {
    val transactor = Transactor(new PooledDataSource(dataSource))
    val own        = RowTable(rows)
    def create()   = transactor.transact(own.create())
    // A concurrent creator may win the race. A second attempt finds its table.
    try create()
    catch { case NonFatal(_) => create() }
    new PostgresStore(transactor, own.rows, tables)
  }

  private enum Part {
    case Step(change: Frag => Frag)
    case Removal(group: String, ids: Set[String])
  }

  // The database clock is shared across nodes. A timestamp fixed for the statement allows an index scan.
  private val Now = sql"(extract(epoch FROM statement_timestamp()) * 1000)::bigint"

  private val Null = sql"NULL::bigint"

  // A conflict leaves nothing to flush. This expression returns false and disables synchronous commit only for this
  // transaction.
  private val SkipSync = sql"set_config('synchronous_commit', 'off', true) IS NULL"

  // Larger statements take disproportionately longer to plan and run.
  private val MostParts = 50

  private def nameOf(part: Int): SqlLiteral = SqlLiteral(s"part$part")

  private val Texts: Json[List[String]] = Json.derived
  private val Keys: Json[List[Key]]     = Json.derived

  private given DbCodec[Key] = DbCodec[(String, String)].biMap(Key(_, _), key => (key.group, key.id))

  private given DbCodec[Row] = DbCodec[(Long, String)].biMap(Row(_, _), row => (row.version, row.text))

  // Stricter isolation or application tables can cause serialization failures and deadlocks even with ordered locks.
  private val StopCodes = Set("40001", "40P01")

  // Data exceptions and constraint violations permanently reject the write.
  private val RefusalClasses = Set("22", "23")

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
