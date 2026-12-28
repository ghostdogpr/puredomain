package app

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

import scala.annotation.tailrec
import scala.concurrent.duration.{Deadline, DurationInt}
import scala.jdk.CollectionConverters.*
import scala.util.Using

import com.augustnagro.magnum.{sql, DbCon}
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import org.testcontainers.postgresql.PostgreSQLContainer

import puredomain.postgres.PostgresStore

// Postgres in Docker. Each store has its own schema and each node its own pool, which is closed after each test.
trait Postgres extends munit.FunSuite with Stores {
  private val pools = new ConcurrentLinkedQueue[HikariDataSource]

  // The isolation level of the pools, or None for the default one of Postgres.
  protected def isolation: Option[String] = None

  protected def tableName: String = "puredomain_rows"

  protected def newStore(dataSource: DataSource): PostgresStore = PostgresStore(dataSource, rows = tableName)

  // The process of Postgres that waits for a lock of `other`, once there is one.
  @tailrec final protected def waiterOf(other: Int, end: Deadline = 10.seconds.fromNow)(using DbCon): Int =
    sql"SELECT pid FROM pg_locks WHERE NOT granted AND $other = ANY (pg_blocking_pids(pid))".query[Int].run().headOption match {
      case Some(pid) => pid
      case None      =>
        assert(end.hasTimeLeft(), "nothing waits")
        waiterOf(other, end)
    }

  def open(): () => PostgresStore = {
    val schema = Postgres.schema()
    () => newStore(newPool(schema))
  }

  // A store whose tables exist, for a role that can only read and write them.
  protected def openAsWriter(): PostgresStore = {
    val schema = Postgres.schema()
    newStore(newPool(schema)): Unit
    newStore(newPool(schema, options = Some(s"-c role=${Postgres.writer(schema)}")))
  }

  // Two stores. The connections of the second one search its own schema, then that of the first one.
  protected def openInFrontOfAnother(): (PostgresStore, PostgresStore) = {
    val (first, second) = (Postgres.schema(), Postgres.schema())
    (newStore(newPool(first)), newStore(newPool(s"$second,$first")))
  }

  protected def newPool(schema: String = Postgres.schema(), options: Option[String] = None): DataSource = {
    val pool = Postgres.pool(schema, isolation, options)
    pools.add(pool): Unit
    pool
  }

  // The value of `synchronous_commit` when each write of `run` that changes a key commits. They share a connection, on
  // which it is `on` at first.
  protected def syncs(run: PostgresStore => Unit): List[String] =
    Using.resource(Postgres.pool(Postgres.schema(), isolation, options = Some("-c synchronous_commit=on"))) { pool =>
      pool.setMaximumPoolSize(1)
      val store = PostgresStore(pool)
      Using.resource(pool.getConnection()) { connection =>
        connection.createStatement().execute(Postgres.syncTrigger): Unit
        connection.commit()
      }
      run(store)
      Using.resource(pool.getConnection()) { connection =>
        val rows = connection.createStatement().executeQuery("SELECT sync FROM syncs ORDER BY n")
        Iterator.continually(rows).takeWhile(_.next()).map(_.getString(1)).toList
      }
    }

  // The names of the tables and of the indexes that `create` makes in a new schema.
  protected def relations(create: DataSource => Unit): Set[String] =
    Using.resource(Postgres.pool(Postgres.schema(), isolation)) { pool =>
      create(pool)
      Using.resource(pool.getConnection()) { connection =>
        val rows = connection.createStatement().executeQuery("SELECT relname FROM pg_class WHERE relnamespace::regnamespace::text = current_schema()")
        Iterator.continually(rows).takeWhile(_.next()).map(_.getString(1)).toSet
      }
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
      // Otherwise, syncing files to the disk takes most of the time of its start.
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

  // A deferred trigger runs at the commit.
  private val syncTrigger =
    """CREATE TABLE syncs (n serial, sync text);
      |CREATE FUNCTION record_sync() RETURNS trigger LANGUAGE plpgsql AS
      |  $$ BEGIN INSERT INTO syncs (sync) VALUES (current_setting('synchronous_commit')); RETURN NULL; END $$;
      |CREATE CONSTRAINT TRIGGER record_sync AFTER INSERT OR UPDATE ON puredomain_rows
      |  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION record_sync()""".stripMargin

  private def pool(schema: String, isolation: Option[String], options: Option[String] = None): HikariDataSource = {
    val config = new HikariConfig
    config.setJdbcUrl(container.getJdbcUrl)
    config.setUsername(container.getUsername)
    config.setPassword(container.getPassword)
    config.addDataSourceProperty("currentSchema", schema)
    // Some applications disable it, and a change that isn't in a transaction is then lost.
    config.setAutoCommit(false)
    config.setMaximumPoolSize(8)
    // In seconds. A test then fails with the error of the store if Postgres doesn't answer.
    config.addDataSourceProperty("socketTimeout", "10")
    config.setMinimumIdle(0)
    isolation.foreach(config.setTransactionIsolation)
    options.foreach(config.addDataSourceProperty("options", _))
    new HikariDataSource(config)
  }
}
