package fixtures

import Stock.Command.{Reserve, Restock}

import puredomain.*
import puredomain.testkit.*

class InvariantsSpec extends munit.FunSuite {
  private val Tasks  = Model(Task)(Keeper)
  private val report =
    """|Task a broke "a task never counts less than nothing" with Remove(3):
       |  before: 1
       |  after:  -2
       |""".stripMargin

  test("a command that breaks an invariant on states fails, naming it") {
    val runtime = TestRuntime(Wallet)
    assertNoDiff(
      intercept[AssertionError](runtime.send(Stock("tea", Restock(-1)))).getMessage,
      """|Stock tea broke "the stock is never negative" with Restock(-1):
         |  before: State(0)
         |  after:  State(-1)
         |""".stripMargin
    )
  }

  test("a command that breaks an invariant on commands fails, naming it and its caller") {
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

  test("a command that breaks an invariant on transitions fails, naming it, and a transition that no case matches isn't checked") {
    val runtime = TestRuntime(Helpdesk)
    assertEquals(runtime.send(Ticket(1, Ticket.Command.Assign("ann")), Agent("bob")), Right(()))
    assertNoDiff(
      intercept[AssertionError](runtime.send(Ticket(1, Ticket.Command.Assign("bob")), Agent("bob"))).getMessage,
      """|Ticket 1 broke "a ticket is reassigned by its assignee" with Assign(bob) from Agent(bob):
         |  before: Assigned(ann)
         |  after:  Assigned(bob)
         |""".stripMargin
    )
  }

  test("a command whose events break invariants on events, which read the states around the whole command, fails, naming them") {
    val runtime = TestRuntime(Loyalty)
    assertNoDiff(
      intercept[AssertionError](runtime.send(Referral("ann", Referral.Command.Refer(List("bob", "ann", "cy"))))).getMessage,
      """|Referral ann broke "a member refers someone else" and "a member refers at most two friends at once" with Refer(List(bob, ann, cy)):
         |  before: State(List())
         |  after:  State(List(bob, ann, cy))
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
    val runtime = TestRuntime(Model(Task))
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

  test("a command whose rule throws fails the test with the exception, even when a policy sent it") {
    lazy val runtime: TestRuntime[Cinema.type] = TestRuntime(
      Cinema,
      new Payments {
        def charge(booking: String)(using CallKey): Answer = {
          runtime.send(Seat(7, Seat.Command.Release)): Unit
          Answer.Refused("no funds")
        }
      },
      new Mail     { def write(to: String, text: String)(using CallKey): Unit = () }
    )
    val error                                  = intercept[AssertionError](runtime.send(Booking("ann", Booking.Command.Request(7))))
    assertNoDiff(
      error.getMessage,
      """|Seat 7 broke "only a held seat is released" (java.util.NoSuchElementException: None.get) with Release:
         |  before: State(None)
         |  after:  State(None)
         |""".stripMargin
    )
    assertEquals(error.getCause.toString, "java.util.NoSuchElementException: None.get")
  }

  test("a rule that throws an error that isn't an exception is named too") {
    val error = intercept[AssertionError](TestRuntime(Model(Broken)).send(Broken("a", Broken.Command.Break)))
    assertNoDiff(
      error.getMessage,
      """|Broken a broke "the sum is computed" (java.lang.StackOverflowError) with Break:
         |  before: 0
         |  after:  1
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

object Broken extends Aggregate[String, Unit] {
  type State = Int

  enum Command[+E, +A] {
    case Break extends Command[Nothing, Unit]
  }

  def initial: State = 0

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Break => update(_ + 1)
  }

  override val invariants = List(
    onState("the sum is computed")(sum => if (sum == 0) true else throw new StackOverflowError())
  )
}
