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
    () => connect(Postgres.pool(schema, isolation))
  }

  /**
    * A store whose tables exist, for a role that can only read and write them.
    */
  protected def openAsWriter(): PostgresStore = {
    val schema = Postgres.schema()
    connect(Postgres.pool(schema, isolation)): Unit
    connect(Postgres.pool(schema, isolation, role = Some(Postgres.writer(schema))))
  }

  /**
    * A store, and one whose schema comes before that of the first one in the schemas that its connections search.
    */
  protected def openInFrontOfAnother(): (PostgresStore, PostgresStore) = {
    val (first, second) = (Postgres.schema(), Postgres.schema())
    (connect(Postgres.pool(first, isolation)), connect(Postgres.pool(s"$second,$first", isolation)))
  }

  private def connect(pool: HikariDataSource): PostgresStore = {
    pools.add(pool): Unit
    PostgresStore(pool)
  }

  override def afterEach(context: AfterEach): Unit = {
    pools.asScala.foreach(_.close())
    pools.clear()
    super.afterEach(context)
  }
}

object Postgres {
  // One for each test JVM, which Testcontainers stops when the JVM exits.
  private lazy val container: PostgreSQLContainer = {
    val container = new PostgreSQLContainer("postgres:19-alpine")
      // It takes most of the time to start otherwise.
      .withEnv("POSTGRES_INITDB_ARGS", "--no-sync")
      .withCommand("postgres", "-c", "max_connections=500", "-c", "fsync=off", "-c", "synchronous_commit=off")
    container.start()
    container
  }

  private val schemas = new AtomicInteger

  private def schema(): String = {
    val name = s"store_${schemas.incrementAndGet()}"
    execute(s"CREATE SCHEMA $name")
    name
  }

  private def writer(schema: String): String = {
    val name = s"${schema}_writer"
    execute(
      s"""CREATE ROLE $name;
         |GRANT USAGE ON SCHEMA $schema TO $name;
         |GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA $schema TO $name""".stripMargin
    )
    name
  }

  private def execute(statements: String): Unit = Using.resource(container.createConnection(""))(_.createStatement().execute(statements): Unit)

  private def pool(schema: String, isolation: Option[String], role: Option[String] = None): HikariDataSource = {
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
    role.foreach(name => config.addDataSourceProperty("options", s"-c role=$name"))
    new HikariDataSource(config)
  }
}
