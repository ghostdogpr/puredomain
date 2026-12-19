package app

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters.*
import scala.util.Using

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import org.testcontainers.postgresql.PostgreSQLContainer

import crucible.postgres.PostgresStore

/**
  * Postgres in Docker, with a schema for each store and a pool of connections for each node, which are closed after each
  * test.
  */
trait Postgres extends munit.FunSuite with Stores {
  private val pools = new ConcurrentLinkedQueue[HikariDataSource]

  /**
    * The isolation level of the pools, unless it is the one that Postgres has by default.
    */
  protected def isolation: Option[String] = None

  def open(): () => PostgresStore = {
    val schema = Postgres.schema()
    () => {
      val pool = Postgres.pool(schema, isolation)
      pools.add(pool): Unit
      PostgresStore(pool)
    }
  }

  override def afterEach(context: AfterEach): Unit = {
    pools.asScala.foreach(_.close())
    pools.clear()
    super.afterEach(context)
  }
}

object Postgres {
  // One for the whole run, which Testcontainers stops when the JVM exits.
  private lazy val container: PostgreSQLContainer = {
    val container = new PostgreSQLContainer("postgres:19-alpine")
      .withCommand("postgres", "-c", "max_connections=500", "-c", "fsync=off", "-c", "synchronous_commit=off")
    container.start()
    container
  }

  private val schemas = new AtomicInteger

  private def schema(): String = {
    val name = s"store_${schemas.incrementAndGet()}"
    Using.resource(container.createConnection("")) {
      _.createStatement().execute(s"CREATE SCHEMA $name"): Unit
    }
    name
  }

  private def pool(schema: String, isolation: Option[String]): HikariDataSource = {
    val config = new HikariConfig
    config.setJdbcUrl(container.getJdbcUrl)
    config.setUsername(container.getUsername)
    config.setPassword(container.getPassword)
    config.addDataSourceProperty("currentSchema", schema)
    // As some applications do, so that a change that isn't in a transaction is lost.
    config.setAutoCommit(false)
    config.setMaximumPoolSize(8)
    config.setMinimumIdle(0)
    isolation.foreach(config.setTransactionIsolation)
    new HikariDataSource(config)
  }
}
