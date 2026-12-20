package shop

import crucible.testkit.*

class ShopRules extends munit.FunSuite {
  // Two prices are enough for one that changes.
  given Sample[Money] = Sample(Money(450), Money(1200))
  // So that an order can be full.
  given Sample[Int]   = Sample(0, 1, 100, -1)

  test("the shop follows its rules in every state that the sample commands of the sample customers reach") {
    Shop.check()
  }
}
