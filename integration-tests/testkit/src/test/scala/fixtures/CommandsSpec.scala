package fixtures

import Account.{Command, Insufficient}

import crucible.testkit.*

class CommandsSpec extends munit.FunSuite {
  private val alice = AccountId("alice")
  private val bob   = AccountId("bob")

  test("a command replies and keeps the state it leaves, which the test runtime reads, the initial state until then") {
    val runtime = TestRuntime(Bank)
    assertEquals(runtime.state(Account, alice), Account.State(0, open = true))
    assertEquals(runtime.send(Account(alice, Command.Deposit(10))), Right(10))
    assertEquals(runtime.state(Account, alice), Account.State(10, open = true))
    assertEquals(runtime.send(Account(alice, Command.Deposit(5))), Right(15))
    assertEquals(runtime.send(Account(alice, Command.Withdraw(3))), Right(12))
  }

  test("a rejected command leaves the state unchanged, even if it updated it before it was rejected") {
    val runtime = TestRuntime(Bank)
    runtime.send(Account(alice, Command.Deposit(10)))
    assertEquals(runtime.send(Account(alice, Command.Withdraw(20))), Left(Insufficient(alice, 10)))
    assertEquals(runtime.send(Account(alice, Command.Withdraw(10))), Right(0))
  }

  test("each instance has its own state, and reads its own id") {
    val runtime = TestRuntime(Bank)
    runtime.send(Account(alice, Command.Deposit(10)))
    runtime.send(Account(bob, Command.Deposit(1)))
    assertEquals(runtime.send(Account(bob, Command.Withdraw(5))), Left(Insufficient(bob, 1)))
    assertEquals(runtime.send(Account(alice, Command.Withdraw(5))), Right(5))
  }

  test("each runtime has its own instances") {
    TestRuntime(Bank).send(Account(alice, Command.Deposit(10)))
    assertEquals(TestRuntime(Bank).send(Account(alice, Command.Deposit(1))), Right(1))
  }

  test("a command sent again with the same id returns its first outcome, a rejection included, and isn't decided again") {
    val runtime = TestRuntime(Bank)
    assertEquals(runtime.send(Account(alice, Command.Withdraw(5)), (), id = "1"), Left(Insufficient(alice, 0)))
    assertEquals(runtime.send(Account(alice, Command.Deposit(10)), (), id = "2"), Right(10))
    assertEquals(runtime.send(Account(alice, Command.Deposit(10)), (), id = "2"), Right(10))
    assertEquals(runtime.send(Account(alice, Command.Withdraw(5)), (), id = "1"), Left(Insufficient(alice, 0)))
    assertEquals(runtime.state(Account, alice), Account.State(10, open = true))
  }

  test("an id identifies one command of one instance") {
    val runtime = TestRuntime(Bank)
    runtime.send(Account(alice, Command.Deposit(10)), (), id = "1")
    assertEquals(runtime.send(Account(bob, Command.Deposit(10)), (), id = "1"), Right(10))
    assertEquals(
      intercept[AssertionError](runtime.send(Account(alice, Command.Withdraw(5)), (), id = "1")).getMessage,
      s"Account $alice was sent Withdraw(5) with the id of Deposit(10). Give each command its own id."
    )
  }

  test("a runtime can't send to, query or read an aggregate that its model doesn't list, even one with the same context") {
    assertNoDiff(
      compileErrors("""TestRuntime(Jobs).send(Account(alice, Command.Deposit(10)))"""),
      """|error:
         |Found:    crucible.Request[fixtures.Account.type, fixtures.Account.Closed.type, Int]
         |Required: crucible.Request[fixtures.Job.type, Any, Any]
         |TestRuntime(Jobs).send(Account(alice, Command.Deposit(10)))
         |                             ^
         |""".stripMargin
    )
    assertNoDiff(
      compileErrors("""TestRuntime(Jobs).query(Account.balance(alice))"""),
      """|error:
         |Found:    fixtures.Account.Query[Nothing, Int]
         |Required: crucible.Query[fixtures.Job.type, Any, Any]
         |TestRuntime(Jobs).query(Account.balance(alice))
         |                                      ^
         |""".stripMargin
    )
    assertNoDiff(
      compileErrors("""TestRuntime(Jobs).state(Account, alice)"""),
      """|error:
         |Found:    fixtures.Account.type
         |Required: fixtures.Job.type
         |TestRuntime(Jobs).state(Account, alice)
         |                       ^
         |""".stripMargin
    )
    // A model that lists views names only its aggregates.
    assertNoDiff(
      compileErrors("""TestRuntime(Loyalty).send(Account(alice, Command.Deposit(10)))"""),
      """|error:
         |Found:    crucible.Request[fixtures.Account.type, fixtures.Account.Closed.type, Int]
         |Required: crucible.Request[
         |  object fixtures.Points | object fixtures.Referral | object fixtures.Card,
         |  Any, Any]
         |TestRuntime(Loyalty).send(Account(alice, Command.Deposit(10)))
         |                                ^
         |""".stripMargin
    )
  }
}
