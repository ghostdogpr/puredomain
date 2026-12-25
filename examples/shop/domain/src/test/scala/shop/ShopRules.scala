package shop

import puredomain.testkit.*

class ShopRules extends munit.FunSuite {
  test("the shop follows its rules in the states that the sample commands reach") {
    Shop.check()
  }
}
