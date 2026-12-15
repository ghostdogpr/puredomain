package fixtures

import Stock.Command.{Reserve, Restock}

import crucible.testkit.TestRuntime

class InvariantsSpec extends munit.FunSuite {

  test("a command that breaks an invariant fails, naming it") {
    val runtime = TestRuntime(Wallet)
    assertNoDiff(
      intercept[AssertionError](runtime.send(Stock("tea", Restock(-1)))).getMessage,
      """|Stock tea broke "the stock is never negative" with Restock(-1):
         |  before: State(0)
         |  after:  State(-1)
         |""".stripMargin
    )
  }

  test("a command that breaks a step invariant fails, naming it and its caller") {
    val runtime = TestRuntime(Hotel)
    runtime.send(Room(12, Room.Command.Book), Guest("ann"))
    assertNoDiff(
      intercept[AssertionError](runtime.send(Room(12, Room.Command.Book), Guest("bob"))).getMessage,
      """|Room 12 broke "a booked room keeps its guest" with Book from Guest(bob):
         |  before: State(Some(ann))
         |  after:  State(Some(bob))
         |""".stripMargin
    )
  }

  test("a command that follows the rules keeps its state, and a rejected one isn't checked") {
    val runtime = TestRuntime(Wallet)
    assertEquals(runtime.send(Stock("tea", Restock(2))), Right(2))
    assertEquals(runtime.send(Stock("tea", Reserve(3))), Left(Stock.OutOfStock(2)))
    assertEquals(runtime.state(Stock, "tea"), Stock.State(2))
  }
}
