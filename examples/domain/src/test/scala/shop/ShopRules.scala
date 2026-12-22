package shop

import crucible.testkit.*

class ShopRules extends munit.FunSuite {
  test("an order follows its rules in every state that the sample commands reach") {
    // Two prices, so that the price of an item can change.
    given Sample[Money] = Sample(Money(450), Money(1200))
    // 100 is the most that an order can have of an item.
    given Sample[Int]   = Sample(0, 1, 100, -1)
    assertHolds(Order.explore())
  }

  test("an inventory follows its rules in every state that the sample commands reach") {
    // Thousands reach the 100,000 items that the shop can hold in few enough states to go through all of them.
    given Sample[Int] = Sample(0, 1_000, 10_000, 20_000, -1)
    assertHolds(Inventory.explore())
  }

  test("a delivery follows its rules in every state that the sample commands reach") {
    assertHolds(Delivery.explore())
  }

  private def assertHolds(exploration: Exploration): Unit =
    assert(exploration.isComplete, exploration.failure.getOrElse(exploration.summary))
}
