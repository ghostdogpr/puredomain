package shop.app

import ox.{never, useCloseableInScope, Ox, OxApp}
import shop.Shop
import sttp.tapir.server.model.ValuedEndpointOutput
import sttp.tapir.server.netty.sync.{NettySyncServer, NettySyncServerBinding, NettySyncServerOptions}

import puredomain.postgres.PostgresStore
import puredomain.runtime.{Runtime, Store}

object ShopApp extends OxApp.Simple {
  // When the process is stopped, the server ends its requests, then the runtime and the pool are closed.
  def run(using Ox): Unit = {
    val pool   = useCloseableInScope(Settings.connect())
    val server = serve(PostgresStore(pool), Settings.port)
    println(s"The shop is open on http://localhost:${server.port}")
    never
  }

  def serve(store: Store, port: Int)(using Ox): NettySyncServerBinding = {
    val shop    = useCloseableInScope(Runtime(Shop, store, BankPayments(new Bank)))
    // The errors of Tapir, such as a missing header, are JSON too.
    val options = NettySyncServerOptions.customiseInterceptors
      .defaultHandlers(error => ValuedEndpointOutput(Endpoints.failure, error), notFoundWhenRejected = true)
      .options
    NettySyncServer(options).port(port).addEndpoints(ShopRoutes(shop)).start()
  }
}
