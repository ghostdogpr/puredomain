package shop.app

import shop.*

class ShopAppSpec extends munit.FunSuite {
  test("ann's order is charged by Billing on the runtime, paid, and counted in the sales of tea") {
    assertEquals(ShopApp.run(new Bank), Right((Order.Status.Paid("ann-42"), Sales.Item(reserved = 2, sold = 2))))
  }
}
