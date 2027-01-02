package puredomain.jdbc.internal

import java.util.concurrent.locks.LockSupport

import scala.annotation.tailrec
import scala.concurrent.duration.FiniteDuration
import scala.util.{Failure, Success, Try}

import com.augustnagro.magnum.{sql, DbCodec, DbCon, DbTx, Frag, SqlLiteral, Transactor}

import puredomain.jdbc.Table
import puredomain.runtime.{CodecFailure, Store, StoreFailure}
import puredomain.runtime.Store.{Key, Row}

// `readOnly` makes a transaction read a single snapshot.
abstract private[puredomain] class JdbcStore(transactor: Transactor, readOnly: Frag, tables: List[Table[?, ?]]) extends Store with caps.Pure {

  // Pools can disable auto-commit. Enable it for single statements to save a round trip.
  final protected val single: Transactor = transactor.withConnectionConfig(_.setAutoCommit(true))

  final protected val appTables: AppTables = new AppTables(tables)(select)

  protected def select(using DbCon)(keys: Set[Key]): Map[Key, Row]

  protected def page(group: String, isReversed: Boolean, rest: Frag)(using DbCon): Vector[(String, Row)]

  protected def retryDelay(error: Throwable): Option[FiniteDuration]

  final def get(keys: Set[Key]): Map[Key, Row] = attempt {
    if (keys.exists(key => appTables.isUsed(key.group))) readAtOnce(appTables.get(keys)) else single.connect(select(keys))
  }

  final def list(group: String, after: Option[String], isReversed: Boolean, limit: Int): Vector[(String, Row)] = attempt {
    val (order, comes)                                       = if (isReversed) (SqlLiteral("DESC"), SqlLiteral("<")) else (SqlLiteral("ASC"), SqlLiteral(">"))
    def start(after: Option[String])                         = after.fold(sql"")(after => sql"AND id $comes $after")
    def read(after: Option[String], limit: Int)(using DbCon) = page(group, isReversed, sql"${start(after)} ORDER BY id $order LIMIT $limit")
    if (appTables.isUsed(group)) readAtOnce(appTables.list(group, after, isReversed, limit)(read)) else single.connect(read(after, limit))
  }

  // The store's versions and the application rows must come from the same snapshot.
  private def readAtOnce[A](run: DbTx ?=> A): A = transactor.transact {
    readOnly.update.run(): Unit
    run
  }

  @tailrec final protected def attempt[A](operation: => A): A =
    Try(operation) match {
      case Success(a)                   => a
      case Failure(error: CodecFailure) => throw error
      case Failure(error)               =>
        retryDelay(error) match {
          case Some(delay) =>
            LockSupport.parkNanos(delay.toNanos)
            attempt(operation)
          case None        => throw StoreFailure(error)
        }
    }
}

private[puredomain] object JdbcStore {
  given DbCodec[Key] = DbCodec.derived
  given DbCodec[Row] = DbCodec.derived

  def causesOf(error: Throwable): Iterator[Throwable] = Iterator.iterate(error)(_.getCause).takeWhile(_ != null)
}
