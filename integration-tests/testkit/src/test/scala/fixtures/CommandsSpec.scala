package fixtures

import Account.{Command, Insufficient}

import crucible.runtime.IdReuse
import crucible.testkit.*

class CommandsSpec extends munit.FunSuite {
  private val alice = AccountId("alice")
  private val bob   = AccountId("bob")

  private def newBank() = TestRuntime(Bank)

  test("a command replies and keeps the state it leaves, which the test runtime reads, the initial state until then") {
    val runtime = newBank()
    assertEquals(runtime.state(Account, alice), Account.State(0, open = true))
    assertEquals(runtime.send(Account(alice, Command.Deposit(10))), Right(10))
    assertEquals(runtime.state(Account, alice), Account.State(10, open = true))
    assertEquals(runtime.send(Account(alice, Command.Deposit(5))), Right(15))
    assertEquals(runtime.send(Account(alice, Command.Withdraw(3))), Right(12))
  }

  test("a rejected command leaves the state unchanged, even if it updated it before it was rejected") {
    val runtime = newBank()
    runtime.send(Account(alice, Command.Deposit(10)))
    assertEquals(runtime.send(Account(alice, Command.Withdraw(20))), Left(Insufficient(alice, 10)))
    assertEquals(runtime.send(Account(alice, Command.Withdraw(10))), Right(0))
  }

  test("each instance has its own state, and reads its own id") {
    val runtime = newBank()
    runtime.send(Account(alice, Command.Deposit(10)))
    runtime.send(Account(bob, Command.Deposit(1)))
    assertEquals(runtime.send(Account(bob, Command.Withdraw(5))), Left(Insufficient(bob, 1)))
    assertEquals(runtime.send(Account(alice, Command.Withdraw(5))), Right(5))
  }

  test("each runtime has its own instances") {
    newBank().send(Account(alice, Command.Deposit(10)))
    assertEquals(newBank().send(Account(alice, Command.Deposit(1))), Right(1))
  }

  test("a command sent again with the same id returns its first outcome, a rejection included, and isn't applied again") {
    val runtime = newBank()
    assertEquals(runtime.send(Account(alice, Command.Withdraw(5)), id = "1"), Left(Insufficient(alice, 0)))
    assertEquals(runtime.send(Account(alice, Command.Deposit(10)), id = "2"), Right(10))
    assertEquals(runtime.send(Account(alice, Command.Deposit(10)), id = "2"), Right(10))
    assertEquals(runtime.send(Account(alice, Command.Withdraw(5)), id = "1"), Left(Insufficient(alice, 0)))
    assertEquals(runtime.state(Account, alice), Account.State(10, open = true))
  }

  test("an id identifies one command of one instance") {
    val runtime = newBank()
    runtime.send(Account(alice, Command.Deposit(10)), id = "1")
    assertEquals(runtime.send(Account(bob, Command.Deposit(10)), id = "1"), Right(10))
    assertEquals(
      intercept[IdReuse](runtime.send(Account(alice, Command.Withdraw(5)), id = "1")).getMessage,
      s"Account $alice was already sent another command, or another context, with the id 1. Give each command its own id."
    )
    assertEquals(runtime.state(Account, alice), Account.State(10, open = true))
  }

  test("a runtime can't send to, query or read an aggregate that its model doesn't list, even one with the same context") {
    assertEquals(
      compileErrors("""TestRuntime(Jobs).send(Account(alice, Command.Deposit(10)))""").linesIterator.take(1).toList,
      List("error: Account isn't listed by the model of this runtime. Add it to the model.")
    )
    assertEquals(
      compileErrors("""TestRuntime(Jobs).query(Account.balance(alice))""").linesIterator.take(1).toList,
      List("error: Account isn't listed by the model of this runtime. Add it to the model.")
    )
    assertEquals(
      compileErrors("""TestRuntime(Jobs).state(Account, alice)""").linesIterator.take(1).toList,
      List("error: Account isn't listed by the model of this runtime. Add it to the model.")
    )
    assertEquals(
      compileErrors("""TestRuntime(Loyalty).send(Account(alice, Command.Deposit(10)))""").linesIterator.take(1).toList,
      List("error: Account isn't listed by the model of this runtime. Add it to the model.")
    )
  }
}
