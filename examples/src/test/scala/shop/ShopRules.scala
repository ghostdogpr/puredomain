package shop

import crucible.testkit.*

class ShopRules extends munit.FunSuite {
  test("the shop follows its rules in every state that the sample commands of the sample customers reach") {
    Shop.check()
  }
}
