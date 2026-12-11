package fixtures

import Account.{Closed, Command, Query}

import crucible.testkit.TestRuntime

class QueriesSpec extends munit.FunSuite {
  private val alice = AccountId("alice")

  test("a query reads the state") {
    val runtime = TestRuntime(Bank)
    assertEquals(runtime.query(Account, alice, Query.Balance), Right(0))
    runtime.send(Account, alice, Command.Deposit(10))
    assertEquals(runtime.query(Account, alice, Query.Balance), Right(10))
    assertEquals(runtime.query(Account, alice, Query.CanWithdraw(20)), Right(false))
  }

  test("a query can be refused") {
    val runtime = TestRuntime(Bank)
    runtime.send(Account, alice, Command.Close)
    assertEquals(runtime.query(Account, alice, Query.CanWithdraw(0)), Left(Closed))
  }

  test("a query reads the instance's id") {
    val runtime = TestRuntime(Bank)
    runtime.send(Account, alice, Command.Deposit(10))
    assertEquals(runtime.query(Account, alice, Query.Statement), Right("alice: 10"))
    assertEquals(runtime.query(Account, AccountId("bob"), Query.Statement), Right("bob: 0"))
  }
}
