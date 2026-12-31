package app

import java.util.concurrent.ConcurrentLinkedQueue
import javax.sql.DataSource

import scala.jdk.CollectionConverters.*

import com.augustnagro.magnum.{sql, SqlLiteral, Transactor}
import com.zaxxer.hikari.HikariDataSource

import puredomain.jdbc.Table
import puredomain.runtime.Store

// Each store gets its own database and each node its own connection pool.
trait Database extends munit.FunSuite with Stores {
  private val pools = new ConcurrentLinkedQueue[HikariDataSource]

  protected def openStore(dataSource: DataSource, tables: List[Table[?, ?]] = Nil): Store

  // Creates a database, and then a pool for it at each call.
  protected def newDatabase(): () => HikariDataSource

  protected def newStore(dataSource: DataSource): Store = openStore(dataSource)

  def open(): () => Store = {
    val newPool = newDatabase()
    () => newStore(newPool())
  }

  // It starts when it is first used, so that a test can change its settings before.
  protected def poolOf(url: String): HikariDataSource = {
    val pool = new HikariDataSource
    pool.setJdbcUrl(url)
    // Some applications disable it, and a change that isn't in a transaction is then lost.
    pool.setAutoCommit(false)
    pool.setMaximumPoolSize(8)
    pool.setMinimumIdle(0)
    pools.add(pool): Unit
    pool
  }

  override def afterEach(context: AfterEach): Unit = {
    pools.asScala.foreach(_.close())
    pools.clear()
    super.afterEach(context)
  }
}

trait Tables extends Database {
  protected def createTables: List[String]

  override protected def newStore(dataSource: DataSource): Store = {
    Transactor(dataSource, _.setAutoCommit(true)).connect(createTables.foreach(create => sql"${SqlLiteral(create)}".update.run(): Unit))
    openStore(dataSource, List(AccountTable, EarningsTable, BillTable, CellTable))
  }
}
