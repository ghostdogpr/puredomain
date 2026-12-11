package fixtures

import Account.{Command, Insufficient}

import crucible.testkit.TestRuntime

class CommandsSpec extends munit.FunSuite {
  private val alice = AccountId("alice")
  private val bob   = AccountId("bob")

  test("a command replies and keeps the state it leaves") {
    val runtime = TestRuntime(Bank)
    assertEquals(runtime.send(Account, alice, Command.Deposit(10)), Right(10))
    assertEquals(runtime.send(Account, alice, Command.Deposit(5)), Right(15))
    assertEquals(runtime.send(Account, alice, Command.Withdraw(3)), Right(12))
  }

  test("a rejected command leaves the state unchanged, even if it updated it before it was rejected") {
    val runtime = TestRuntime(Bank)
    runtime.send(Account, alice, Command.Deposit(10))
    assertEquals(runtime.send(Account, alice, Command.Withdraw(20)), Left(Insufficient(alice, 10)))
    assertEquals(runtime.send(Account, alice, Command.Withdraw(10)), Right(0))
  }

  test("each instance has its own state, and reads its own id") {
    val runtime = TestRuntime(Bank)
    runtime.send(Account, alice, Command.Deposit(10))
    runtime.send(Account, bob, Command.Deposit(1))
    assertEquals(runtime.send(Account, bob, Command.Withdraw(5)), Left(Insufficient(bob, 1)))
    assertEquals(runtime.send(Account, alice, Command.Withdraw(5)), Right(5))
  }

  test("each runtime has its own instances") {
    TestRuntime(Bank).send(Account, alice, Command.Deposit(10))
    assertEquals(TestRuntime(Bank).send(Account, alice, Command.Deposit(1)), Right(1))
  }

  test("a command to an aggregate that the model doesn't list fails") {
    val error = intercept[IllegalArgumentException](TestRuntime(Bank).send(Document, "home", Document.Command.Edit))
    assertEquals(error.getMessage, "The model doesn't list fixtures.Document.")
  }
}
