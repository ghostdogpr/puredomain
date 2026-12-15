package fixtures

import Account.{Command, Insufficient, State}

import crucible.testkit.{Inspection, TestRuntime}

class InspectionSpec extends munit.FunSuite {
  private val alice = AccountId("alice")

  test("inspect shows the state before and after a command, and its reply, without changing the runtime") {
    val runtime = TestRuntime(Bank)
    runtime.send(Account(alice, Command.Deposit(10)))
    assertEquals(runtime.inspect(Account(alice, Command.Withdraw(4))), Inspection(State(10, open = true), Right(6), State(6, open = true)))
    assertEquals(runtime.query(Account.balance(alice)), Right(10))
  }

  test("inspect shows a rejected command leaving the state as it was, even if it wrote before rejecting") {
    val runtime = TestRuntime(Bank)
    runtime.send(Account(alice, Command.Deposit(10)))
    assertEquals(
      runtime.inspect(Account(alice, Command.Withdraw(15))),
      Inspection(State(10, open = true), Left(Insufficient(alice, 10)), State(10, open = true))
    )
  }

  test("inspect sends the command with a context in a model that has one") {
    val runtime = TestRuntime(Wiki)
    assertEquals(
      runtime.inspect(Document("home", Document.Command.Edit), Editor("ann", admin = false)),
      Inspection(Document.State(Nil, locked = false), Right(List("ann")), Document.State(List("ann"), locked = false))
    )
  }
}
