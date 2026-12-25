package shop.app

import shop.Shop
import sttp.tapir.server.model.ValuedEndpointOutput
import sttp.tapir.server.netty.zio.{NettyZioServer, NettyZioServerBinding, NettyZioServerOptions}
import zio.{Console, RIO, RLayer, Scope, Task, TaskLayer, ZIO, ZIOAppDefault, ZLayer}

import puredomain.postgres.PostgresStore
import puredomain.runtime.{Store, ZioRuntime}

object ShopApp extends ZIOAppDefault {

  // When the process is stopped, the server ends its requests, then the runtime and the pool are closed.
  def run: Task[Nothing] =
    ZIO
      .scoped(serve(Settings.port).flatMap(server => Console.printLine(s"The shop is open on http://localhost:${server.port}")) *> ZIO.never)
      .provide(postgres, Bank.layer, shop)

  private val postgres: TaskLayer[Store] =
    ZLayer.scoped {
      ZIO.fromAutoCloseable(ZIO.attemptBlocking(Settings.connect())).flatMap(pool => ZIO.attemptBlocking(PostgresStore(pool)))
    }

  val shop: RLayer[Store & Bank, ZioRuntime[Shop]] =
    for {
      store   <- ZLayer.service[Store]
      bank    <- ZLayer.service[Bank]
      runtime <- ZioRuntime.layer(Shop, store.get, BankPayments(bank.get))
    } yield runtime

  def serve(port: Int): RIO[ZioRuntime[Shop] & Scope, NettyZioServerBinding[Any]] = {
    // The errors of Tapir, such as a missing header, are JSON too.
    val options = NettyZioServerOptions
      .customiseInterceptors[Any]
      .defaultHandlers(error => ValuedEndpointOutput(Endpoints.failure, error), notFoundWhenRejected = true)
      .options
    ZIO.serviceWithZIO[ZioRuntime[Shop]] { shop =>
      ZIO.acquireRelease(NettyZioServer(options).port(port).addEndpoints(ShopRoutes(shop)).start())(_.stop().orDie)
    }
  }
}
