package shop

import crucible.testkit.*

class ShopRules extends munit.FunSuite {
  // Two prices, so that the price of an item can change.
  given Sample[Money] = Sample(Money(450), Money(1200))
  // 100 is the most that an order can have of an item.
  given Sample[Int]   = Sample(0, 1, 100, -1)

  // Exploring everything takes too long.
  test("the shop follows its rules in every state that 20 sample commands of the sample customers reach") {
    Shop.check(upTo = 20)
  }
}
