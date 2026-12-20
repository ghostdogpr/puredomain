package crucible.sqlite

import java.sql.Connection

import scala.concurrent.duration.{Duration, FiniteDuration}
import scala.util.control.NonFatal

import crucible.runtime.{Json, Store, StoreFailure}
import crucible.runtime.Store.*
import crucible.sqlite.internal.{Database, Tables}
import crucible.sqlite.internal.Database.*
import crucible.sqlite.internal.Database.Parameter.{Null, Number, Text}

/**
  * A [[Store]] that keeps everything in a SQLite file, as JSON texts, so that the runtimes of one machine can share it:
  * {{{
  * Using.resource(SQLiteStore("bank.db")) { store =>
  *   Using.resource(Runtime(Bank, store))(serve)
  * }
  * }}}
  * The application closes it after its runtimes. The file can't be on a network drive. While it is open, SQLite keeps two others
  * beside it, whose names end with `-wal` and `-shm`, and which belong to it.
  */
final class SQLiteStore private (database: Database) extends Store with AutoCloseable {
  import SQLiteStore.*

  def get(partition: Partition, keys: Set[Key]): Map[Key, Value] = attempt {
    _.query(
      """SELECT key, version, value FROM crucible_keys
         WHERE name = ? AND id = ? AND key IN (SELECT value FROM json_each(?)) AND value IS NOT NULL""",
      Text(partition.name),
      Text(partition.id),
      texts(keys)
    )(row => Key(row.getString(1)) -> Value(row.getLong(2), row.getString(3))).toMap
  }

  def read(partition: Partition, stream: Key, after: Long, limit: Int): Vector[Entry] = attempt {
    _.query(
      "SELECT position, entry FROM crucible_stream_entries WHERE name = ? AND id = ? AND key = ? AND position > ? ORDER BY position LIMIT ?",
      (place(partition, stream) :+ Number(after) :+ Number(limit))*
    )(row => Entry(row.getLong(1), row.getString(2)))
  }

  def write(partition: Partition, changes: Map[Key, Change]): Boolean = attempt { connection =>
    connection.transact(changes.forall((key, change) => make(connection, place(partition, key), change)))
  }

  // Whether the key had the version that is expected. If not, what it changed has to be rolled back.
  private def make(connection: Connection, place: Seq[Parameter], change: Change): Boolean = {
    val size = change.put.size + change.append.size
    // The delay of the next wake time, and how this time joins the one that the key has.
    val wake = change.wake match {
      case None                      => (delay = None, time = "wake")
      case Some(Wake.Start)          => (delay = Some(Duration.Zero), time = "coalesce(wake, excluded.wake)")
      case Some(Wake.Advance(delay)) => (delay = Some(delay), time = "min(coalesce(wake, excluded.wake), excluded.wake)")
      case Some(Wake.Set(delay))     => (delay = delay, time = "excluded.wake")
    }
    connection
      .query(
        s"""INSERT INTO crucible_keys (name, id, key, version, value, wake) VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT DO UPDATE SET
              version = version + excluded.version,
              value = coalesce(excluded.value, value),
              wake = ${wake.time}
            RETURNING version""",
        (place :+
          Number(size) :+
          change.put.fold(Null)(Text(_)) :+
          wake.delay.fold(Null)(delay => Number(timeAfter(delay))))*
      )(_.getLong(1))
      .forall { version =>
        val isExpected = change.expect.forall(_ == version - size)
        if (isExpected) {
          change.append.zipWithIndex.foreach { (entry, i) =>
            connection.query(
              "INSERT INTO crucible_stream_entries (name, id, key, position, entry) VALUES (?, ?, ?, ?, ?) RETURNING position",
              (place :+ Number(version - change.append.size + i + 1) :+ Text(entry))*
            )(_ => ()): Unit
          }
          change.trim.foreach { position =>
            connection.query(
              "DELETE FROM crucible_stream_entries WHERE name = ? AND id = ? AND key = ? AND position <= ? RETURNING position",
              (place :+ Number(position))*
            )(_ => ()): Unit
          }
        }
        isExpected
      }
  }

  // It takes the key whose wake time came first, so that each is found in the end. The index finds the first one that each key has
  // without reading the next ones, nor what the others have, even if nothing takes those.
  def take(keys: Set[Key], lease: FiniteDuration): Option[Claim] = attempt { connection =>
    val now = System.currentTimeMillis()
    connection
      .query(
        """UPDATE crucible_keys SET wake = ?, version = version + 1
           WHERE (name, id, key) = (
             SELECT name, id, key FROM crucible_keys
             WHERE (key, wake) = (
               SELECT candidates.value, (SELECT min(wake) FROM crucible_keys WHERE key = candidates.value AND wake <= ?) AS first
               FROM json_each(?) AS candidates WHERE first IS NOT NULL ORDER BY first LIMIT 1
             )
             LIMIT 1
           )
           RETURNING name, id, key, version, value""",
        Number(now + lease.toMillis),
        Number(now),
        texts(keys)
      )(row => Claim(Partition(row.getString(1), row.getString(2)), Key(row.getString(3)), row.getLong(4), Option(row.getString(5))))
      .headOption
  }

  /**
    * Closes the file, once the operations that run have ended. Those that come after it fail.
    */
  def close(): Unit = database.close()

  private def attempt[A](operation: Connection => A): A =
    try database.use(operation)
    catch {
      case error: InterruptedException =>
        Thread.currentThread().interrupt()
        throw StoreFailure(error)
      case NonFatal(error)             => throw StoreFailure(error)
    }
}

object SQLiteStore {

  /**
    * The store in the file at `path`. It creates the file and its tables unless they exist, and throws if it can't. It blocks the
    * calling thread, so wrap it in `ZIO.attemptBlocking` on ZIO.
    */
  def apply(path: String): SQLiteStore = {
    val database = Database.open(path)
    try database.use(Tables.create)
    catch {
      case error: Throwable =>
        database.close()
        throw error
    }
    new SQLiteStore(database)
  }

  // Several texts as one, a JSON array, as SQLite takes them in a query.
  private val Texts: Json[List[String]] = Json.derived

  private def texts(keys: Set[Key]): Parameter = Text(Texts.encode(keys.toList))

  private def place(partition: Partition, key: Key): Seq[Parameter] = Seq(Text(partition.name), Text(partition.id), Text(key))

  // In milliseconds. The processes that share the file have the same clock.
  private def timeAfter(delay: FiniteDuration): Long = System.currentTimeMillis() + delay.toMillis
}
