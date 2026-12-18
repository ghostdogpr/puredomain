package crucible.postgres

import java.sql.SQLException
import javax.sql.DataSource

import scala.concurrent.duration.FiniteDuration
import scala.util.boundary
import scala.util.boundary.break
import scala.util.control.NonFatal

import com.augustnagro.magnum.{batchUpdate, sql, DbCon, Transactor}

import crucible.postgres.internal.{Tables, Texts}
import crucible.runtime.{Json, Store, StoreFailure}
import crucible.runtime.Store.*

/**
  * A [[Store]] that keeps everything in Postgres, as JSON texts, so that the runtimes of several nodes can share it:
  * {{{
  * val store = PostgresStore(dataSource)
  * Using.resource(Runtime(Shop, store, BankPayments(bank)))(serve)
  * }}}
  * The application owns `dataSource`, such as a pool of connections, and closes it after its runtimes.
  *
  * Where the runtime is created, the codec of each type of the model is derived with jsoniter-scala's
  * `JsonCodecMaker.make`, unless a `JsonValueCodec` of the type is given there.
  */
final class PostgresStore private (transactor: Transactor) extends Store {
  import PostgresStore.*

  type Stored    = String
  type Format[A] = Json[A]

  def records: Store.Format[Record[String], String] = Texts.records

  def get(keys: Set[Key[String]]): Map[Key[String], Versioned[String]] = attempt {
    val byText = keys.map(key => text(key) -> key).toMap
    val found  = transactor.connect {
      sql"""SELECT key, version, value FROM crucible_keys
            WHERE key IN (SELECT json_array_elements_text(${Texts.array(byText.keys.toList)}::json)) AND value IS NOT NULL"""
        .query[(String, Long, String)]
        .run()
    }
    found.flatMap((key, version, value) => byText.get(key).map(_ -> Versioned(version, value))).toMap
  }

  def read(stream: Key[String], after: Long): Vector[String] = attempt {
    transactor.connect {
      sql"""SELECT entry FROM crucible_stream_entries
            WHERE key = ${text(stream)} AND position > $after ORDER BY position""".query[String].run()
    }
  }

  def write(batch: Batch[String]): Result[String] = attempt {
    try boundary(transactor.transact(writeBatch(batch)))
    catch { case error: Exception if isConcurrent(error) => Result.Conflict }
  }

  // It locks every row that it checks or changes, in the same order as other writes so that they don't deadlock, and changes
  // them once every check passed. A check that fails rolls back the rows that the locks inserted.
  private def writeBatch(batch: Batch[String])(using DbCon, boundary.Label[Result[String]]): Result[String] = {
    val Batch(values, streams, queues) = batch
    val found                          =
      lockKeys(values.insert.map(_.key).toList ++ values.expect.keys ++ values.put.keys ++ streams.expect.keys ++ streams.append.keys)
    values.insert.flatMap(one => found.get(one.key)).flatMap(_.value).foreach(first => break(Result.Exists(first)))
    val tokens                         = lockLines(queues.finish.map(f => (f.claim.queue, f.claim.id)).toList ++ queues.add.map(a => (a.queue, a.id)))
    def version(key: Key[String])      = found.get(key).fold(0L)(_.version)
    val moved                          = (values.expect.iterator ++ streams.expect).exists((key, expected) => version(key) != expected)
    val stale                          = queues.finish.exists(f => !tokens.get((f.claim.queue, f.claim.id)).flatten.contains(f.claim.token))
    if (moved || stale) break(Result.Conflict)

    (values.put ++ values.insert).foreach { (key, value) =>
      sql"UPDATE crucible_keys SET version = version + 1, value = $value WHERE key = ${text(key)}".update.run(): Unit
    }
    streams.append.foreach { (key, entries) =>
      val from = version(key)
      batchUpdate(entries.zipWithIndex) { (entry, i) =>
        sql"INSERT INTO crucible_stream_entries (key, position, entry) VALUES (${text(key)}, ${from + i + 1}, $entry)".update
      }: Unit
      sql"UPDATE crucible_keys SET version = ${from + entries.size} WHERE key = ${text(key)}".update.run(): Unit
    }
    queues.finish.foreach { f =>
      val (queue, id) = (f.claim.queue, f.claim.id)
      val ordered     = sql"SELECT seq FROM crucible_queue_entries WHERE queue = $queue AND id = $id ORDER BY due, seq"
      val after       = f match {
        case Finish.Remove(_, done)          =>
          sql"DELETE FROM crucible_queue_entries WHERE queue = $queue AND id = $id AND seq IN ($ordered LIMIT $done)".update.run(): Unit
          0L
        case Finish.Replace(_, entry, after) =>
          sql"UPDATE crucible_queue_entries SET value = $entry WHERE queue = $queue AND id = $id AND seq IN ($ordered LIMIT 1)".update.run(): Unit
          after.toMillis.max(0L)
      }
      sql"UPDATE crucible_lines SET token = NULL, free = clock + $after WHERE queue = $queue AND id = $id".update.run(): Unit
    }
    // The clock of the line is the time of this write, and never goes back.
    queues.add.foreach { a =>
      batchUpdate(a.values) { value =>
        sql"""INSERT INTO crucible_queue_entries (queue, id, due, value)
              SELECT queue, id, clock + ${a.after.toMillis.max(0L)}, $value FROM crucible_lines WHERE queue = ${a.queue} AND id = ${a.id}""".update
      }: Unit
    }
    tokens.keys.foreach { (queue, id) =>
      sql"""UPDATE crucible_lines SET head = (SELECT min(due) FROM crucible_queue_entries e WHERE e.queue = $queue AND e.id = $id)
            WHERE queue = $queue AND id = $id""".update.run(): Unit
      sql"DELETE FROM crucible_lines WHERE queue = $queue AND id = $id AND head IS NULL".update.run(): Unit
    }
    Result.Done
  }

  // Each lock inserts the row that it locks if there is none, so that a check that it is missing holds until the commit.
  private def lockKeys(keys: List[Key[String]])(using DbCon): Map[Key[String], Versioned[Option[String]]] =
    keys.distinct
      .sortBy(text)
      .flatMap { key =>
        sql"""INSERT INTO crucible_keys (key, version) VALUES (${text(key)}, 0)
            ON CONFLICT (key) DO UPDATE SET version = crucible_keys.version
            RETURNING version, value""".query[(Long, Option[String])].run().map((version, value) => key -> Versioned(version, value))
      }
      .toMap

  // It also moves the clock of each line to now, unless the clock of the database went back.
  private def lockLines(lines: List[(String, String)])(using DbCon): Map[(String, String), Option[Long]] =
    lines.distinct.sorted.flatMap { (queue, id) =>
      sql"""INSERT INTO crucible_lines (queue, id, free, clock) VALUES ($queue, $id, 0, $Now)
            ON CONFLICT (queue, id) DO UPDATE SET clock = greatest(crucible_lines.clock, EXCLUDED.clock)
            RETURNING token""".query[Option[Long]].run().map((queue, id) -> _)
    }.toMap

  def take(queues: List[String], lease: FiniteDuration, limit: Int): Option[Claim[String]] = attempt {
    transactor.transact {
      val taken = sql"""UPDATE crucible_lines AS l SET token = nextval('crucible_tokens'), clock = t.now, free = t.now + ${lease.toMillis}
                        FROM (
                          SELECT queue, id, greatest(clock, $Now) AS now FROM crucible_lines
                          WHERE queue IN (SELECT json_array_elements_text(${Texts.array(queues)}::json))
                            AND head IS NOT NULL AND greatest(head, free) <= $Now
                          ORDER BY greatest(head, free) LIMIT 1 FOR UPDATE SKIP LOCKED
                        ) AS t
                        WHERE l.queue = t.queue AND l.id = t.id
                        RETURNING l.queue, l.id, l.token, l.clock""".query[(String, String, Long, Long)].run()
      taken.headOption.map { (queue, id, token, now) =>
        val entries = sql"""SELECT value FROM crucible_queue_entries WHERE queue = $queue AND id = $id AND due <= $now
                            ORDER BY due, seq LIMIT $limit""".query[String].run()
        Claim(token, queue, id, entries)
      }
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
    transactor.transact(Tables.create())
    new PostgresStore(transactor)
  }

  // The time of the database, in milliseconds, so that nodes agree on it. It is that of the start of the statement, which
  // Postgres can look up in an index, unlike `clock_timestamp()`.
  private val Now = sql"(extract(epoch FROM statement_timestamp()) * 1000)::bigint"

  // A key as one text, whose id is the last element, so that two keys that differ have texts that differ.
  private def text(key: Key[String]): String = Texts.array(key.names :+ key.id)

  // Errors that Postgres stops a write with because of another one at the same time. The sorted locks prevent them at READ
  // COMMITTED, but a database or a pool can default to a stricter isolation level.
  private val Concurrent = Set("40001", "40P01")

  private def attempt[A](operation: => A): A =
    try operation
    catch { case NonFatal(error) => throw StoreFailure(error) }

  private def isConcurrent(error: Throwable): Boolean = error match {
    case failed: SQLException if Concurrent.contains(failed.getSQLState) => true
    case _                                                               => Option(error.getCause).exists(isConcurrent)
  }
}
