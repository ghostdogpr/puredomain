package shop.app

import zio.{ZIO, ZLayer}

import puredomain.runtime.Store

class ZioSpec extends munit.ZSuite with ShopAppSpec {
  protected def testShop(name: String)(check: Client => Unit): Unit =
    testZ(name) {
      ZIO
        .scoped(ShopApp.serve(port = 0).flatMap(server => ZIO.attemptBlocking(check(Client(server.port)))))
        .provide(ZLayer.succeed(Store.inMemory()), Bank.layer, ShopApp.shop)
    }
}
