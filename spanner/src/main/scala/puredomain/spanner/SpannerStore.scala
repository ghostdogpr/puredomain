package puredomain.spanner

import javax.sql.DataSource

import scala.concurrent.duration.{DurationLong, FiniteDuration}
import scala.jdk.CollectionConverters.*
import scala.util.Random
import scala.util.control.NonFatal

import com.augustnagro.magnum.{sql, DbCodec, DbCon, DbTx, Frag, SqlLiteral, Transactor}
import com.google.cloud.spanner.{DmlBatchUpdateCountVerificationFailedException, ErrorCode, Key as RowKey, Mutation, SpannerException, Value}
import com.google.cloud.spanner.jdbc.CloudSpannerJdbcConnection

import puredomain.jdbc.Table
import puredomain.jdbc.internal.{JdbcStore, PooledDataSource}
import puredomain.jdbc.internal.JdbcStore.{causesOf, given}
import puredomain.runtime.CodecFailure
import puredomain.runtime.Store.*
import puredomain.runtime.internal.Times
import puredomain.spanner.internal.RowTable

/**
  * A Spanner `Store` that multiple nodes can share. Give it a connection pool, which the application closes after its
  * runtimes. Spanner limits a state or a view value to 2.6 million characters.
  */
final class SpannerStore private (transactor: Transactor, table: RowTable, tables: List[Table[?, ?]])
  extends JdbcStore(transactor, readOnly = sql"SET TRANSACTION READ ONLY", tables) {
  import SpannerStore.*
  import table.{name, rows, rowsBy}

  protected def select(using DbCon)(keys: Set[Key]): Map[Key, Row] =
    sql"SELECT r.`group`, r.id, r.version, r.text FROM ${tableOf(keys)} JOIN$Seek $rows AS r ON $isSameKey".query[(Key, Row)].run().toMap

  // Spanner reads the primary key in its own order only, and would scan the whole group for the last rows.
  protected def page(group: String, isReversed: Boolean, rest: Frag)(using DbCon): Vector[(String, Row)] =
    sql"SELECT id, version, text FROM ${if (isReversed) rowsBy("id") else rows} WHERE `group` = $group $rest".query[(String, Row)].run()

  protected def retryDelay(error: Throwable): Option[FiniteDuration] = causeOf(error).collect {
    // The driver also gives this code to a batch that changes another number of rows than it guessed, which never succeeds.
    case cause if cause.getErrorCode == ErrorCode.ABORTED && !cause.isInstanceOf[DmlBatchUpdateCountVerificationFailedException] =>
      val millis = cause.getRetryDelayInMillis
      (if (millis >= 0) millis else Random.between(1L, 10L)).millis
  }

  def write(expect: Map[Key, Long], put: Map[Key, String], remove: Set[Key], schedule: Map[Key, Schedule]): Boolean = attempt {
    val texts   = appTables.refer(put)
    val changed = put.keySet ++ schedule.keySet
    change {
      val entries    = lock(expect.keySet ++ changed, text = SqlLiteral("''"))
      val isExpected = entries.forall((key, entry) => expect.get(key).forall(_ == entry.row.version))
      if (isExpected) {
        val changes = appTables.changes(put)
        buffer(
          entries.collect { case (key, entry) if changed(key) => save(key, entry, texts.get(key), schedule.get(key)) } ++
            remove.map(key => Mutation.delete(name, RowKey.of(key.group, key.id)))
        )
        // The parent of an interleaved row is missing.
        refuse(ErrorCode.NOT_FOUND)(changes.foreach(change => change))
        // The commit is too large. An invalid statement has the same code.
        refuse(ErrorCode.INVALID_ARGUMENT)(summon[DbTx].connection.commit())
      }
      isExpected
    }
  }

  private def save(key: Key, entry: Entry, text: Option[String], schedule: Option[Schedule]): Mutation = {
    val isNew = entry.row.version == 0
    val row   = keyOn(if (isNew) Mutation.newInsertOrUpdateBuilder(name) else Mutation.newUpdateBuilder(name), key)
    text.orElse(Option.when(isNew)("")).foreach(text => row.set("version").to(entry.row.version + 1).set("text").to(text))
    schedule.map(Times.after(entry.times, _, entry.now)).foreach { times =>
      row.set("due").to(valueOf(times.due, Times.Never.due)).set("held").to(valueOf(times.held, Times.Never.held))
    }
    row.build()
  }

  // Most searches find nothing, so they take no locks. The rows are checked again once they are locked.
  def take(groups: Set[String], lease: FiniteDuration, limit: Int): Vector[(Key, Row)] = attempt {
    val found = single.connect {
      sql"""SELECT candidate, id FROM UNNEST(${arrayOf(groups)}) AS candidate, UNNEST(ARRAY(
              SELECT id FROM ${rowsBy("ready")}
              WHERE `group` = candidate AND ready IS NOT NULL AND ready <= $Now ORDER BY ready LIMIT ${limit.max(Window)}
            )) AS id WITH OFFSET AS place ORDER BY place""".query[Key].run()
    }
    // Shuffling the groups prevents starvation. Two servers usually take different blocks, so they don't wait for each
    // other's locks.
    val some  = Random
      .shuffle(found.groupBy(_.group).values.toList)
      .flatMap(keys => Random.shuffle(keys.grouped(Block).toList).flatten)
      .take(limit)
      .toSet
    if (some.isEmpty) Vector.empty
    else
      change {
        val (claims, holds) = lock(some, text = SqlLiteral("r.text")).collect {
          case (key, Entry(row, times, now)) if times.ready <= now =>
            val version = row.version + 1
            val held    = now + lease.toMillis
            (key -> row.copy(version = version), keyOn(Mutation.newUpdateBuilder(name), key).set("version").to(version).set("held").to(held).build())
        }.unzip
        buffer(holds)
        claims
      }
  }

  def lag(groups: Set[String]): FiniteDuration = attempt {
    single.connect {
      sql"""SELECT IFNULL(GREATEST(0, $Now - MIN(due)), 0) FROM UNNEST(${arrayOf(groups)}) AS candidate, UNNEST(ARRAY(
              SELECT due FROM ${rowsBy("due")} WHERE `group` = candidate AND due IS NOT NULL ORDER BY due LIMIT 1
            )) AS due""".query[Long].run().headOption.getOrElse(0L).millis
    }
  }

  // The driver retries by comparing the results of the same statements, which include the time.
  private def change[A](run: DbTx ?=> A): A = transactor.transact {
    sql"SET LOCAL RETRY_ABORTS_INTERNALLY = FALSE".update.run(): Unit
    run
  }

  // Gives an entry for each key, with version 0 if its row is missing.
  private def lock(keys: Set[Key], text: SqlLiteral)(using DbCon): Vector[(Key, Entry)] =
    sql"""@{LOCK_SCANNED_RANGES=exclusive}
          SELECT key_group, key_id, IFNULL(r.version, 0), IFNULL($text, ''),
                 IFNULL(r.due, ${Times.Never.due}), IFNULL(r.held, ${Times.Never.held}), $Now
          FROM ${tableOf(keys)} LEFT JOIN$Seek $rows AS r ON $isSameKey""".query[(Key, Entry)].run()

  private def buffer(mutations: Iterable[Mutation])(using tx: DbTx): Unit =
    tx.connection.unwrap(classOf[CloudSpannerJdbcConnection]).bufferedWrite(mutations.asJava)
}

object SpannerStore {

  /**
    * Opens the table `rows`, creating it and its indexes if missing. This call blocks. Changing `rows` does not migrate
    * data.
    *
    * Use `tables` to store aggregate states or view entries in application tables. Stop nodes that lack the mapping
    * first. Existing JSON values move to the mapped table on their next update.
    */
  def apply(dataSource: DataSource, rows: String = "puredomain_rows", tables: List[Table[?, ?]] = Nil): SpannerStore = {
    val transactor = Transactor(new PooledDataSource(dataSource))
    val own        = RowTable(rows)
    transactor.withConnectionConfig(_.setAutoCommit(true)).connect(own.create())
    new SpannerStore(transactor, own, tables)
  }

  private given DbCodec[Times] = DbCodec.derived

  final private case class Entry(row: Row, times: Times, now: Long) derives DbCodec

  // `take` searches a window of each group and splits it into blocks. Their size is fixed, since blocks that overlap in
  // part make servers wait for each other in chains.
  private val Window = 512
  private val Block  = 16

  private val Now = sql"UNIX_MILLIS(CURRENT_TIMESTAMP())"

  // Looks up each key by the primary key, since a scan would also lock the other rows.
  private val Seek = SqlLiteral("@{FORCE_JOIN_ORDER=TRUE, JOIN_METHOD=APPLY_JOIN}")

  private def tableOf(keys: Set[Key]): Frag = {
    val all = keys.toList
    sql"""UNNEST(${arrayOf(all.map(_.group))}) AS key_group WITH OFFSET AS i
          JOIN@{JOIN_METHOD=HASH_JOIN} UNNEST(${arrayOf(all.map(_.id))}) AS key_id WITH OFFSET AS j ON i = j"""
  }

  private val isSameKey = sql"r.`group` = key_group AND r.id = key_id"

  private def keyOn(row: Mutation.WriteBuilder, key: Key): Mutation.WriteBuilder = row.set("group").to(key.group).set("id").to(key.id)

  private def valueOf(time: Long, never: Long): Value = Value.int64(Option.when(time != never)(Long.box(time)).orNull)

  private def arrayOf(texts: Iterable[String]): Frag = Frag(
    "?",
    Seq(texts),
    (statement, i) => {
      statement.setArray(i, statement.getConnection.createArrayOf("STRING", texts.toArray))
      i + 1
    }
  )

  // The data breaks a limit or a constraint, so the write can never succeed.
  private val Refusals = Set(ErrorCode.FAILED_PRECONDITION, ErrorCode.OUT_OF_RANGE, ErrorCode.ALREADY_EXISTS)

  private def refuse(other: ErrorCode)(change: => Unit): Unit =
    try change
    catch { case NonFatal(error) if causeOf(error).map(_.getErrorCode).exists(code => code == other || Refusals(code)) => throw CodecFailure(error) }

  private def causeOf(error: Throwable): Option[SpannerException] = causesOf(error).collectFirst { case cause: SpannerException => cause }
}
