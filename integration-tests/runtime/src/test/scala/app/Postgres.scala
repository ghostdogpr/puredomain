package app

import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

import scala.annotation.tailrec
import scala.concurrent.duration.{Deadline, DurationInt}
import scala.util.Using

import com.augustnagro.magnum.{sql, DbCon, SqlLiteral, Transactor}
import com.zaxxer.hikari.HikariDataSource
import org.testcontainers.postgresql.PostgreSQLContainer

import puredomain.jdbc.Table
import puredomain.postgres.PostgresStore
import puredomain.runtime.Store

trait Postgres extends Database {
  protected def isolation: Option[String] = None

  protected def tableName: String = "puredomain_rows"

  protected def openStore(dataSource: DataSource, tables: List[Table[?, ?]]): Store = PostgresStore(dataSource, tableName, tables)

  protected def newDatabase(): () => HikariDataSource = {
    val schema = Postgres.schema()
    () => newPool(schema)
  }

  @tailrec final protected def waiterOf(other: Int, end: Deadline = 10.seconds.fromNow)(using DbCon): Int =
    sql"SELECT pid FROM pg_locks WHERE NOT granted AND $other = ANY (pg_blocking_pids(pid))".query[Int].run().headOption match {
      case Some(pid) => pid
      case None      =>
        assert(end.hasTimeLeft(), "nothing waits")
        waiterOf(other, end)
    }

  protected def openAsWriter(): Store = {
    val schema = Postgres.schema()
    newStore(newPool(schema)): Unit
    newStore(newPool(schema, options = Some(s"-c role=${Postgres.writer(schema)}")))
  }

  // Two stores. The connections of the second one search its own schema, then that of the first one.
  protected def openInFrontOfAnother(): (Store, Store) = {
    val (first, second) = (Postgres.schema(), Postgres.schema())
    (newStore(newPool(first)), newStore(newPool(s"$second,$first")))
  }

  protected def newPool(schema: String = Postgres.schema(), options: Option[String] = None): HikariDataSource = {
    val pool = poolOf(Postgres.container.getJdbcUrl)
    pool.setUsername(Postgres.container.getUsername)
    pool.setPassword(Postgres.container.getPassword)
    pool.addDataSourceProperty("currentSchema", schema)
    pool.addDataSourceProperty("socketTimeout", "10")
    isolation.foreach(pool.setTransactionIsolation)
    options.foreach(pool.addDataSourceProperty("options", _))
    pool
  }

  // A single connection exposes changes to synchronous_commit that leak into the next transaction.
  protected def syncs(run: PostgresStore => Unit): List[String] = {
    val pool  = newPool(options = Some("-c synchronous_commit=on"))
    pool.setMaximumPoolSize(1)
    val store = PostgresStore(pool)
    Transactor(pool).transact(sql"${SqlLiteral(Postgres.syncTrigger)}".update.run()): Unit
    run(store)
    Transactor(pool).connect(sql"SELECT sync FROM syncs ORDER BY n".query[String].run()).toList
  }

  protected def relations(create: DataSource => Unit): Set[String] = {
    val pool = newPool()
    create(pool)
    Transactor(pool).connect(sql"SELECT relname FROM pg_class WHERE relnamespace::regnamespace::text = current_schema()".query[String].run()).toSet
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

  private val syncTrigger =
    """CREATE TABLE syncs (n serial, sync text);
      |CREATE FUNCTION record_sync() RETURNS trigger LANGUAGE plpgsql AS
      |  $$ BEGIN INSERT INTO syncs (sync) VALUES (current_setting('synchronous_commit')); RETURN NULL; END $$;
      |CREATE CONSTRAINT TRIGGER record_sync AFTER INSERT OR UPDATE ON puredomain_rows
      |  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION record_sync()""".stripMargin
}
