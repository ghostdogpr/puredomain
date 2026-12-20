package crucible.sqlite.internal

import java.sql.{Connection, PreparedStatement, ResultSet, SQLException, Types}
import java.util.concurrent.locks.ReentrantLock

import scala.annotation.tailrec
import scala.util.Using
import scala.util.control.NonFatal

import org.sqlite.SQLiteDataSource

/**
  * A connection to a SQLite file, which threads use in turns.
  */
final private[sqlite] class Database private (connection: Connection) extends AutoCloseable {
  private val turn = new ReentrantLock

  /**
    * Runs `operation`, again each time that another connection has locked the file. It throws an `InterruptedException` if its thread
    * is interrupted while it waits.
    */
  @tailrec def use[A](operation: Connection => A): A = {
    // An interruption only ends a wait, so a thread that was interrupted before can still take a turn that is free.
    if (!turn.tryLock()) turn.lockInterruptibly()
    val result =
      try Some(operation(connection))
      catch { case error: SQLException if Database.isLocked(error) => None }
      finally turn.unlock()
    result match {
      case Some(a) => a
      case None    =>
        // Not in SQLite, where an interruption doesn't end the wait, which would also stop the garbage collector on Native. The other
        // threads have their turn meanwhile, since a lock doesn't prevent reads.
        Thread.sleep(1)
        use(operation)
    }
  }

  def close(): Unit = {
    turn.lock()
    try connection.close()
    finally turn.unlock()
  }
}

private[sqlite] object Database {

  def open(path: String): Database = {
    val source = new SQLiteDataSource
    source.setUrl(s"jdbc:sqlite:$path")
    new Database(source.getConnection())
  }

  enum Parameter {
    case Text(value: String)
    case Number(value: Long)
    case Null
  }

  extension (connection: Connection) {

    /**
      * The rows of a statement, which returns some even if it writes. On Native, only `executeQuery` frees a prepared statement.
      */
    def query[A](sql: String, parameters: Parameter*)(row: ResultSet => A): Vector[A] =
      Using.resource(connection.prepareStatement(sql)) { statement =>
        parameters.zipWithIndex.foreach((parameter, i) => bind(statement, i + 1, parameter))
        // SQLite is done with the statement once there is no next row.
        Using.resource(statement.executeQuery())(rows => Iterator.continually(rows).takeWhile(_.next()).map(row).toVector)
      }

    /**
      * Runs a statement that returns no rows. On Native, `Statement.execute` ignores errors.
      */
    def run(sql: String): Unit = Using.resource(connection.createStatement())(_.executeUpdate(sql): Unit)

    /**
      * Runs `body` in a transaction, which is rolled back unless it returns `true`. It locks the file first, so that only its start can
      * find it locked.
      */
    def transact(body: => Boolean): Boolean = {
      run("BEGIN IMMEDIATE")
      try {
        val isDone = body
        run(if (isDone) "COMMIT" else "ROLLBACK")
        isDone
      } catch {
        case error: Throwable =>
          // It fails when SQLite has already rolled back.
          try run("ROLLBACK")
          catch { case NonFatal(_) => () }
          throw error
      }
    }
  }

  private def bind(statement: PreparedStatement, i: Int, parameter: Parameter): Unit = parameter match {
    case Parameter.Text(value)   => statement.setString(i, value)
    case Parameter.Number(value) => statement.setLong(i, value)
    case Parameter.Null          => statement.setNull(i, Types.NULL)
  }

  // The driver of Native gives no error code.
  private def isLocked(error: SQLException): Boolean = Option(error.getMessage).exists(_.contains("database is locked"))
}
