package fixtures

import Account.{Command, Insufficient, State}

import puredomain.testkit.*

class InspectionSpec extends munit.FunSuite {
  private val alice = AccountId("alice")

  test("inspect shows the state before and after a command, and its reply, without changing the runtime") {
    val runtime = TestRuntime(Bank)
    runtime.send(Account(alice, Command.Deposit(10)))
    assertEquals(runtime.inspect(Account(alice, Command.Withdraw(4))), Inspection(State(10, open = true), Right(6), State(6, open = true), Vector()))
    assertEquals(runtime.query(Account.balance(alice)), Right(10))
  }

  test("inspect shows a rejected command leaving the state as it was, even if it wrote before rejecting") {
    val runtime = TestRuntime(Bank)
    runtime.send(Account(alice, Command.Deposit(10)))
    assertEquals(
      runtime.inspect(Account(alice, Command.Withdraw(15))),
      Inspection(State(10, open = true), Left(Insufficient(alice, 10)), State(10, open = true), Vector())
    )
  }

  test("inspect shows the events a command would emit and the state that an event-sourced aggregate's events would leave") {
    val runtime = TestRuntime(Loyalty)
    runtime.send(Points("ann", Points.Command.Earn(5)))
    assertEquals(
      runtime.inspect(Points("ann", Points.Command.Spend(2))),
      Inspection(Points.State(5), Right(3), Points.State(3), Vector(Points.Event.Spent(2)))
    )
    assertEquals(runtime.state(Points, "ann"), Points.State(5))
  }

  test("inspect shows the events in the order a command emits them, and none when it is rejected after emitting one") {
    val runtime = TestRuntime(Loyalty)
    assertEquals(
      runtime.inspect(Referral("ann", Referral.Command.Refer(List("bob", "cy")))).events,
      Vector(Referral.Event.Referred("bob"), Referral.Event.Referred("cy"))
    )
    assertEquals(
      runtime.inspect(Referral("ann", Referral.Command.Refer(List("bob", "bob")))),
      Inspection(Referral.State(Nil), Left(Referral.AlreadyReferred("bob")), Referral.State(Nil), Vector())
    )
    assertEquals(runtime.read(Activity("ann")), Nil)
  }

  test("inspect sends the command with a context to an aggregate that reads one") {
    val runtime = TestRuntime(Wiki)
    assertEquals(
      runtime.inspect(Document("home", Document.Command.Edit), Editor("ann", admin = false)),
      Inspection(Document.State(Nil, locked = false), Right(List("ann")), Document.State(List("ann"), locked = false), Vector())
    )
  }
}
