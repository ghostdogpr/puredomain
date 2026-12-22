package shop

import crucible.testkit.*

class ShopRules extends munit.FunSuite {
  // Two prices, so that the price of an item can change.
  given Sample[Money] = Sample(Money(450), Money(1200))
  // 100 is the most that an order can have of an item, and 10,000 the most that a restock can add, so that the shop gets full.
  given Sample[Int]   = Sample(0, 1, 100, 10_000, -1)

  test("the shop follows its rules in the states that the sample commands reach") {
    Shop.check(maxStates = 100_000)
  }
}
