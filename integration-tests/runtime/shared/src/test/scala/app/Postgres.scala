package app

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters.*
import scala.util.Using

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import org.testcontainers.postgresql.PostgreSQLContainer

import crucible.postgres.PostgresStore
import crucible.runtime.{Json, Store}

/**
  * Postgres in Docker, with a schema for each store and a pool of connections for each node, which are closed after each
  * test.
  */
trait Postgres extends munit.FunSuite with Stores {
  type Kept = String

  given text: Store.Format[String, String] = summon[Json[String]]

  private val pools = new ConcurrentLinkedQueue[HikariDataSource]

  def open(): () => PostgresStore = {
    val schema = Postgres.schema()
    () => {
      val pool = Postgres.pool(schema)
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

  private def pool(schema: String): HikariDataSource = {
    val config = new HikariConfig
    config.setJdbcUrl(container.getJdbcUrl)
    config.setUsername(container.getUsername)
    config.setPassword(container.getPassword)
    config.setSchema(schema)
    config.setMaximumPoolSize(8)
    config.setMinimumIdle(0)
    new HikariDataSource(config)
  }
}
