package fixtures

import Account.{Closed, Command}

import crucible.testkit.TestRuntime

class QueriesSpec extends munit.FunSuite {
  private val alice = AccountId("alice")

  test("a query reads the state") {
    val runtime = TestRuntime(Bank)
    assertEquals(runtime.query(Account.balance(alice)), Right(0))
    runtime.send(Account(alice, Command.Deposit(10)))
    assertEquals(runtime.query(Account.balance(alice)), Right(10))
    assertEquals(runtime.query(Account.canWithdraw(alice, 20)), Right(false))
  }

  test("a query can be refused") {
    val runtime = TestRuntime(Bank)
    runtime.send(Account(alice, Command.Close))
    assertEquals(runtime.query(Account.canWithdraw(alice, 0)), Left(Closed))
  }

  test("a query reads the instance's id") {
    val runtime = TestRuntime(Bank)
    runtime.send(Account(alice, Command.Deposit(10)))
    assertEquals(runtime.query(Account.statement(alice)), Right("alice: 10"))
    assertEquals(runtime.query(Account.statement(AccountId("bob"))), Right("bob: 0"))
  }
}
