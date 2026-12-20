package shop.app

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import ox.{never, useCloseableInScope, Ox, OxApp}
import shop.Shop
import sttp.tapir.server.model.ValuedEndpointOutput
import sttp.tapir.server.netty.sync.{NettySyncServer, NettySyncServerBinding, NettySyncServerOptions}

import crucible.postgres.PostgresStore
import crucible.runtime.{Runtime, Store}

/**
  * The shop as an HTTP server that keeps its data in Postgres.
  */
object ShopApp extends OxApp.Simple {
  // By default, the database that compose.yaml starts.
  private val databaseUrl      = sys.env.getOrElse("DATABASE_URL", "jdbc:postgresql://localhost:5432/shop")
  private val databaseUser     = sys.env.getOrElse("DATABASE_USER", "shop")
  private val databasePassword = sys.env.getOrElse("DATABASE_PASSWORD", "shop")
  private val port             = sys.env.getOrElse("PORT", "8080").toInt

  // When the process is stopped, the server ends its requests, then the runtime and the pool are closed.
  def run(using Ox): Unit = {
    val config = new HikariConfig
    config.setJdbcUrl(databaseUrl)
    config.setUsername(databaseUser)
    config.setPassword(databasePassword)
    val pool   = useCloseableInScope(new HikariDataSource(config))
    val server = serve(PostgresStore(pool), port)
    println(s"The shop is open on http://localhost:${server.port}")
    never
  }

  def serve(store: Store, port: Int)(using Ox): NettySyncServerBinding = {
    val shop    = useCloseableInScope(Runtime(Shop, store, BankPayments(new Bank)))
    // The errors of Tapir, such as a missing header, are JSON too.
    val options = NettySyncServerOptions.customiseInterceptors
      .defaultHandlers(error => ValuedEndpointOutput(ShopRoutes.failure, error), notFoundWhenRejected = true)
      .options
    NettySyncServer(options).port(port).addEndpoints(ShopRoutes(shop)).start()
  }
}
