package shop.app

import ox.supervised

import puredomain.runtime.Store

class DirectSpec extends ShopAppSpec {
  protected def testShop(name: String)(check: Client => Unit): Unit =
    test(name)(supervised(check(Client(ShopApp.serve(Store.inMemory(), port = 0).port))))
}
