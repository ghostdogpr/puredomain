package fixtures

import Stock.Command.{Reserve, Restock}

import crucible.*
import crucible.testkit.*

class InvariantsSpec extends munit.FunSuite {
  private val Tasks  = Model[Unit](Task)(Keeper)
  private val report =
    """|Task a broke "a task never counts less than nothing" with Remove(3):
       |  before: 1
       |  after:  -2
       |""".stripMargin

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

  test("a command that breaks an invariant isn't saved and fails the test, even when a policy sent it and ignores the failure") {
    val runtime = TestRuntime(
      Tasks,
      new Later {
        def keep(send: () => Unit)(using CallKey): Unit =
          try send()
          catch { case _: AssertionError => () }
      }
    )
    assertNoDiff(intercept[AssertionError](runtime.send(Task("a", Task.Command.Add))).getMessage, report)
    assertEquals(runtime.state(Task, "a"), 1)
  }

  test("a scheduled command that breaks an invariant isn't saved and fails the test that advances to its time") {
    val runtime = TestRuntime(Model[Unit](Task))
    runtime.send(Task("a", Task.Command.Add))
    runtime.send(Task("a", Task.Command.RemoveLater(3)))
    runtime.advance(59.minutes)
    assertNoDiff(intercept[AssertionError](runtime.advance(1.day)).getMessage, report)
    assertEquals(runtime.state(Task, "a"), 1)
  }

  test("a command that a capability sends to the runtime and that breaks an invariant fails the test") {
    lazy val runtime: TestRuntime[Tasks.type] = TestRuntime(
      Tasks,
      new Later { def keep(send: () => Unit)(using CallKey): Unit = runtime.send(Task("a", Task.Command.Remove(3))): Unit }
    )
    assertNoDiff(intercept[AssertionError](runtime.send(Task("a", Task.Command.Add))).getMessage, report)
  }

  test("a command that follows the rules keeps its state, and a rejected one isn't checked") {
    val runtime = TestRuntime(Wallet)
    assertEquals(runtime.send(Stock("tea", Restock(2))), Right(2))
    assertEquals(runtime.send(Stock("tea", Reserve(3))), Left(Stock.OutOfStock(2)))
    assertEquals(runtime.state(Stock, "tea"), Stock.State(2))
  }
}
