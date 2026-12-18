package crucible.postgres

import java.sql.SQLException
import javax.sql.DataSource

import scala.concurrent.duration.FiniteDuration
import scala.util.boundary
import scala.util.boundary.break
import scala.util.control.NonFatal

import com.augustnagro.magnum.{batchUpdate, sql, DbCodec, DbCon, Frag, Transactor}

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
  import PostgresStore.{*, given}

  type Stored    = String
  type Format[A] = Json[A]

  def records: Store.Format[Record[String], String] = Texts.records

  def get(partition: Partition[String], keys: Set[Key[String]]): Map[Key[String], Versioned[String]] = attempt {
    val byText = keys.map(key => text(key) -> key).toMap
    val found  = transactor.connect {
      sql"""SELECT key, version, value FROM crucible_keys
            WHERE key IN (SELECT json_array_elements_text(${Texts.array(byText.keys.toList)}::json)) AND ${in(partition)} AND value IS NOT NULL"""
        .query[(String, Versioned[String])]
        .run()
    }
    found.flatMap((key, value) => byText.get(key).map(_ -> value)).toMap
  }

  def read(partition: Partition[String], stream: Key[String], after: Long): Vector[String] = attempt {
    transactor.connect {
      sql"""SELECT entry FROM crucible_stream_entries
            WHERE key = ${text(stream)} AND ${in(partition)} AND position > $after ORDER BY position""".query[String].run()
    }
  }

  def list(key: Key[String]): Map[Partition[String], Versioned[String]] = attempt {
    transactor.connect {
      sql"SELECT name, id, version, value FROM crucible_keys WHERE key = ${text(key)} AND value IS NOT NULL"
        .query[(Partition[String], Versioned[String])]
        .run()
        .toMap
    }
  }

  def write(partition: Partition[String], batch: Batch[String]): Boolean = attempt {
    orIfConcurrent(false)(boundary(transactor.transact(writeBatch(partition, batch))))
  }

  // It locks every row that it checks or changes, in the same order as other writes so that they don't deadlock, and changes
  // them once every check passed. A check that fails rolls back the rows that the locks inserted.
  private def writeBatch(partition: Partition[String], batch: Batch[String])(using DbCon, boundary.Label[Boolean]): Boolean = {
    def line(queue: String) = sql"queue = $queue AND ${in(partition)}"
    val versions            = lockKeys(partition, batch.expect.keySet ++ batch.put.keys ++ batch.append.keys)
    val tokens              = lockLines(partition, batch.finish.map(_.claim.queue).toSet ++ batch.add.map(_.queue))
    val isStale             = batch.finish.exists(f => !tokens.get(f.claim.queue).flatten.contains(f.claim.token))
    if (isStale || batch.expect.exists((key, expected) => !versions.get(key).contains(expected))) break(false)

    batch.put.foreach { (key, value) =>
      sql"UPDATE crucible_keys SET version = version + 1, value = $value WHERE key = ${text(key)} AND ${in(partition)}".update.run(): Unit
    }
    batch.append.foreach { (key, entries) =>
      val from = versions.getOrElse(key, 0L)
      batchUpdate(entries.zipWithIndex) { (entry, i) =>
        sql"""INSERT INTO crucible_stream_entries (key, name, id, position, entry)
              VALUES (${text(key)}, ${partition.name}, ${partition.id}, ${from + i + 1}, $entry)""".update
      }: Unit
      sql"UPDATE crucible_keys SET version = ${from + entries.size} WHERE key = ${text(key)} AND ${in(partition)}".update.run(): Unit
    }
    batch.finish.foreach { f =>
      val claim = line(f.claim.queue)
      val order = sql"SELECT seq FROM crucible_queue_entries WHERE $claim ORDER BY due, seq"
      val after = f match {
        case Finish.Remove(_, done)          =>
          sql"DELETE FROM crucible_queue_entries WHERE $claim AND seq IN ($order LIMIT $done)".update.run(): Unit
          0L
        case Finish.Replace(_, entry, after) =>
          sql"UPDATE crucible_queue_entries SET value = $entry WHERE $claim AND seq IN ($order LIMIT 1)".update.run(): Unit
          after.toMillis.max(0L)
      }
      sql"UPDATE crucible_lines SET token = NULL, free = clock + $after WHERE $claim".update.run(): Unit
    }
    // The clock of the line is the time of this write, and never goes back.
    batch.add.foreach { a =>
      batchUpdate(a.values) { value =>
        sql"""INSERT INTO crucible_queue_entries (queue, name, id, due, value)
              SELECT queue, name, id, clock + ${a.after.toMillis.max(0L)}, $value FROM crucible_lines WHERE ${line(a.queue)}""".update
      }: Unit
    }
    tokens.keys.foreach { queue =>
      sql"UPDATE crucible_lines SET head = (SELECT min(due) FROM crucible_queue_entries WHERE ${line(queue)}) WHERE ${line(queue)}".update.run(): Unit
      sql"DELETE FROM crucible_lines WHERE ${line(queue)} AND head IS NULL".update.run(): Unit
    }
    true
  }

  // Each lock inserts the row that it locks if there is none, so that a check that it is missing holds until the commit.
  private def lockKeys(partition: Partition[String], keys: Set[Key[String]])(using DbCon): Map[Key[String], Long] =
    keys.toList
      .sortBy(text)
      .flatMap { key =>
        sql"""INSERT INTO crucible_keys (key, name, id, version) VALUES (${text(key)}, ${partition.name}, ${partition.id}, 0)
              ON CONFLICT (key, name, id) DO UPDATE SET version = crucible_keys.version
              RETURNING version""".query[Long].run().map(key -> _)
      }
      .toMap

  // It also moves the clock of each line to now, unless the clock of the database went back.
  private def lockLines(partition: Partition[String], queues: Set[String])(using DbCon): Map[String, Option[Long]] =
    queues.toList.sorted.flatMap { queue =>
      sql"""INSERT INTO crucible_lines (queue, name, id, free, clock) VALUES ($queue, ${partition.name}, ${partition.id}, 0, $Now)
            ON CONFLICT (queue, name, id) DO UPDATE SET clock = greatest(crucible_lines.clock, EXCLUDED.clock)
            RETURNING token""".query[Option[Long]].run().map(queue -> _)
    }.toMap

  def take(queues: List[String], lease: FiniteDuration, limit: Int): Option[Claim[String]] = attempt {
    orIfConcurrent(None)(transactor.transact {
      val taken = sql"""UPDATE crucible_lines AS l SET token = nextval('crucible_tokens'), clock = t.now, free = t.now + ${lease.toMillis}
                        FROM (
                          SELECT queue, name, id, greatest(clock, $Now) AS now FROM crucible_lines
                          WHERE queue IN (SELECT json_array_elements_text(${Texts.array(queues)}::json))
                            AND head IS NOT NULL AND greatest(head, free) <= $Now
                          ORDER BY greatest(head, free) LIMIT 1 FOR UPDATE SKIP LOCKED
                        ) AS t
                        WHERE l.queue = t.queue AND l.name = t.name AND l.id = t.id
                        RETURNING l.queue, l.name, l.id, l.token, l.clock""".query[(String, Partition[String], Long, Long)].run()
      taken.headOption.map { (queue, partition, token, now) =>
        val entries = sql"""SELECT value FROM crucible_queue_entries WHERE queue = $queue AND ${in(partition)} AND due <= $now
                            ORDER BY due, seq LIMIT $limit""".query[String].run()
        Claim(token, partition, queue, entries)
      }
    })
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

  // A key as one text: its names as a JSON array, then the JSON text of its id, so that two keys that differ have texts that
  // differ.
  private def text(key: Key[String]): String = Texts.array(key.names) + key.id.getOrElse("")

  private given DbCodec[Versioned[String]] = DbCodec[(Long, String)].biMap(Versioned(_, _), value => (value.version, value.value))

  private given DbCodec[Partition[String]] = DbCodec[(String, String)].biMap(Partition(_, _), partition => (partition.name, partition.id))

  private def in(partition: Partition[String]): Frag = sql"name = ${partition.name} AND id = ${partition.id}"

  // Errors that Postgres stops a transaction with because of another one at the same time. The sorted locks prevent them at READ
  // COMMITTED, but a database or a pool can default to a stricter isolation level.
  private val Concurrent = Set("40001", "40P01")

  private def attempt[A](operation: => A): A =
    try operation
    catch { case NonFatal(error) => throw StoreFailure(error) }

  // `other` if Postgres stops `transaction` because of another one, which leaves nothing written.
  private def orIfConcurrent[A](other: A)(transaction: => A): A =
    try transaction
    catch { case error: Exception if isConcurrent(error) => other }

  private def isConcurrent(error: Throwable): Boolean = error match {
    case failed: SQLException if Concurrent.contains(failed.getSQLState) => true
    case _                                                               => Option(error.getCause).exists(isConcurrent)
  }
}
