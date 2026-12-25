package airport.app

import java.nio.file.Path

import scala.concurrent.duration.*

import airport.*
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import ox.{never, useCloseableInScope, Ox, OxApp}
import sttp.shared.Identity
import sttp.tapir.emptyInput
import sttp.tapir.files.staticFilesGetServerEndpoint
import sttp.tapir.server.model.ValuedEndpointOutput
import sttp.tapir.server.netty.{NettyConfig, NettySocketConfig}
import sttp.tapir.server.netty.sync.{NettySyncServer, NettySyncServerBinding, NettySyncServerOptions}

import puredomain.postgres.PostgresStore
import puredomain.runtime.{Runtime, Store}

object AirportApp extends OxApp.Simple {
  // The files that `npm run build` writes. The server runs in the root of the repository.
  private val page = Path.of("examples/airport/web/dist")

  // When the process is stopped, the travellers leave, the server ends its requests, then the runtime and the pool are
  // closed.
  def run(using Ox): Unit = {
    val push    = new PushService
    val airport = open(connect(), new OpenMeteo, push)
    val server  = serve(airport, push, sys.env.getOrElse("PORT", "8080").toInt)
    Travellers.arrive(airport)
    println(s"Blackbird Air is open on http://localhost:${server.port}")
    if (!page.resolve("index.html").toFile.exists) println("The page isn't built yet: run `npm ci && npm run build` in examples/airport/web.")
    never
  }

  private def connect()(using Ox): Store =
    sys.env.get("DATABASE_URL").fold(Store.inMemory()) { url =>
      val config = new HikariConfig
      config.setJdbcUrl(url)
      // The database may still be starting.
      config.setInitializationFailTimeout(30.seconds.toMillis)
      PostgresStore(useCloseableInScope(new HikariDataSource(config)))
    }

  def open(store: Store, weather: Weather, push: PushService)(using Ox): Runtime[BlackbirdAir] = {
    val airport = useCloseableInScope(Runtime(BlackbirdAir, store, weather, push))
    airport.send(Schedule(Airport.Hub.code, Schedule.Command.Start))
    airport
  }

  def serve(airport: Runtime[BlackbirdAir], push: PushService, port: Int)(using Ox): NettySyncServerBinding = {
    // The errors of Tapir, such as a missing header, are JSON too.
    val options = NettySyncServerOptions.customiseInterceptors
      .defaultHandlers(error => ValuedEndpointOutput(Endpoints.failure, error), notFoundWhenRejected = true)
      .options
    // The port can be used again as soon as the server has stopped.
    val config  = NettyConfig.default.socketConfig(NettySocketConfig.default.withReuseAddress)
    NettySyncServer(options, config)
      .port(port)
      .addEndpoints(AirportRoutes(airport, push))
      .addEndpoint(staticFilesGetServerEndpoint[Identity](emptyInput)(page.toString))
      .start()
  }
}
