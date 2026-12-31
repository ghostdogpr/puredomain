package app

import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

import scala.util.control.NonFatal

import com.zaxxer.hikari.HikariDataSource
import org.testcontainers.gcloud.SpannerEmulatorContainer
import org.testcontainers.utility.DockerImageName

import puredomain.jdbc.Table
import puredomain.runtime.Store
import puredomain.spanner.SpannerStore

trait Spanner extends Database {
  protected def openStore(dataSource: DataSource, tables: List[Table[?, ?]]): Store = SpannerStore(dataSource, tables = tables)

  protected def newDatabase(): () => HikariDataSource = {
    val url = Spanner.newUrl()
    () => poolOf(url)
  }

  // The emulator refuses a schema change during another one or a transaction.
  override protected def newStore(dataSource: DataSource): Store =
    try super.newStore(dataSource)
    catch { case NonFatal(error) if error.getMessage.contains("concurrent schema change") => newStore(dataSource) }
}

object Spanner {
  // One for each test JVM, which Testcontainers stops when the JVM exits.
  private lazy val container: SpannerEmulatorContainer = {
    val container = new SpannerEmulatorContainer(DockerImageName.parse("gcr.io/cloud-spanner-emulator/emulator:1.5.59"))
    container.start()
    container
  }

  private val databases = new AtomicInteger

  // The driver creates the instance and its database when it connects. An instance can't have more than 100 databases.
  private def newUrl(): String =
    s"jdbc:cloudspanner://${container.getEmulatorGrpcEndpoint}/projects/tests/instances/store${databases.incrementAndGet()}/databases/store;autoConfigEmulator=true"
}
