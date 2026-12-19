package crucible.postgres

import java.sql.SQLException
import javax.sql.DataSource

import scala.annotation.tailrec
import scala.concurrent.duration.{Duration, FiniteDuration}
import scala.util.{boundary, Failure, Random, Success, Try}
import scala.util.boundary.break
import scala.util.control.NonFatal

import com.augustnagro.magnum.{batchUpdate, sql, DbCodec, DbCon, Frag, Transactor}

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

  def get(partition: Partition, keys: Set[Key]): Map[Key, Value] = attempt {
    // An array, so that Postgres looks up each key in the index instead of reading all those of the partition.
    transactor.connect {
      sql"""SELECT key, version, value FROM crucible_keys
            WHERE ${in(partition)} AND key = ANY (ARRAY(SELECT json_array_elements_text(${Texts.encode(keys.toList)}::json))) AND value IS NOT NULL"""
        .query[(Key, Value)]
        .run()
        .toMap
    }
  }

  def read(partition: Partition, stream: Key, after: Long, limit: Int): Vector[Entry] = attempt {
    transactor.connect {
      sql"""SELECT position, entry FROM crucible_stream_entries
            WHERE ${at(partition, stream)} AND position > $after ORDER BY position LIMIT $limit""".query[Entry].run()
    }
  }

  def write(partition: Partition, batch: Batch): Boolean = attempt {
    boundary(transactor.transact(writeBatch(partition, batch)))
  }

  // Each key has one statement, which also locks its row, or the one that it inserts, so that what it checks holds until the commit.
  // Every write goes through the keys in the same order, so that they don't deadlock.
  private def writeBatch(partition: Partition, batch: Batch)(using DbCon, boundary.Label[Boolean]): Boolean = {
    val keys = batch.expect.keySet ++ batch.put.keySet ++ batch.append.keySet ++ batch.trim.keySet ++ batch.wake.keySet
    keys.toList.sorted[String].foreach { key =>
      val texts = batch.append.getOrElse(key, Vector.empty)
      val count = batch.put.get(key).size + texts.size
      // The delay of the next wake time, and how this time joins the one that the key has.
      val wake  = batch.wake.get(key) match {
        case None                      => (delay = None, time = sql"crucible_keys.wake")
        case Some(Wake.Start)          => (delay = Some(Duration.Zero), time = sql"coalesce(crucible_keys.wake, EXCLUDED.wake)")
        // `least` ignores NULL.
        case Some(Wake.Advance(delay)) => (delay = Some(delay), time = sql"least(crucible_keys.wake, EXCLUDED.wake)")
        case Some(Wake.Set(delay))     => (delay = delay, time = sql"EXCLUDED.wake")
      }
      sql"""INSERT INTO crucible_keys (name, id, key, version, value, wake)
            VALUES (${partition.name}, ${partition.id}, $key, $count, ${batch.put.get(key)}, $Now + ${wake.delay.map(_.toMillis)})
            ON CONFLICT (name, id, key) DO UPDATE SET
              version = crucible_keys.version + EXCLUDED.version,
              value = coalesce(EXCLUDED.value, crucible_keys.value),
              wake = ${wake.time}
            RETURNING version""".query[Long].run().foreach { version =>
        if (batch.expect.get(key).exists(_ + count != version)) break(false)
        batchUpdate(texts.zipWithIndex) { (text, i) =>
          sql"""INSERT INTO crucible_stream_entries (name, id, key, position, entry)
                VALUES (${partition.name}, ${partition.id}, $key, ${version - texts.size + i + 1}, $text)""".update
        }: Unit
      }
      batch.trim.get(key).foreach { position =>
        sql"DELETE FROM crucible_stream_entries WHERE ${at(partition, key)} AND position <= $position".update.run(): Unit
      }
    }
    true
  }

  // It looks for the keys in another order each time and stops at the first one that it can take, so that each is found in the
  // end. The index finds what one key has to give without reading what the others have, even if nothing takes those.
  def take(keys: Set[Key], lease: FiniteDuration): Option[Claim] = attempt {
    // In a transaction, since the connections of a pool may not commit by themselves.
    transactor.transact {
      sql"""UPDATE crucible_keys SET wake = $Now + ${lease.toMillis}, version = version + 1
            WHERE (name, id, key) = (
              SELECT name, id, key FROM json_array_elements_text(${Texts.encode(Random.shuffle(keys.toList))}::json) AS keys (candidate)
              CROSS JOIN LATERAL (
                SELECT name, id, key FROM crucible_keys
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

  // Several texts as one, a JSON array, as Postgres takes them in a query.
  private val Texts: Json[List[String]] = Json.derived

  private given DbCodec[Key] = DbCodec[String].biMap(Key(_), identity)

  private given DbCodec[Value] = DbCodec[(Long, String)].biMap(Value(_, _), value => (value.version, value.text))

  private given DbCodec[Partition] = DbCodec[(String, String)].biMap(Partition(_, _), partition => (partition.name, partition.id))

  private given DbCodec[Entry] = DbCodec[(Long, String)].biMap(Entry(_, _), entry => (entry.position, entry.text))

  private def in(partition: Partition): Frag = sql"name = ${partition.name} AND id = ${partition.id}"

  private def at(partition: Partition, key: Key): Frag = sql"${in(partition)} AND key = $key"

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
