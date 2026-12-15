package shop

import crucible.testkit.*

class ShopRules extends munit.FunSuite {
  test("whatever the customers send, the shop follows its rules") {
    Shop.check()
  }
}
