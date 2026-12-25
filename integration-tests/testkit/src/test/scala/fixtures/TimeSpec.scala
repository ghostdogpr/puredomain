package fixtures

import java.time.Instant

import Loan.Command.Lend
import Trial.Command.{Pay, Start}

import puredomain.*
import puredomain.testkit.*

class TimeSpec extends munit.FunSuite {
  private val start = Instant.parse("1970-01-01T00:00:00Z")

  test("a command, an inspection, a query and a rule read the time, which starts in 1970 and only moves with advance") {
    val runtime = TestRuntime(Library)
    assertEquals(runtime.now, start)
    runtime.advance(1.day)
    val dueAt   = Instant.parse("1970-01-16T00:00:00Z")
    assertEquals(runtime.inspect(Loan("emma", Lend)).result, Right(dueAt))
    assertEquals(runtime.send(Loan("emma", Lend)), Right(dueAt))
    assertEquals(runtime.now + 14.days, dueAt)
    runtime.advance(14.days)
    assertEquals(runtime.query(Loan.isLate("emma")), Right(false))
    runtime.advance(1.second)
    assertEquals(runtime.query(Loan.isLate("emma")), Right(true))
    assertEquals(runtime.send(Loan("emma", Lend)), Left(Loan.TooLate(dueAt)))
  }

  test("a guard and a transition read the time") {
    val runtime = TestRuntime(Library)
    runtime.send(Trial("ann", Start))
    runtime.send(Trial("bob", Start))
    runtime.advance(13.days)
    runtime.send(Trial("ann", Pay))
    assertEquals(runtime.state(Trial, "ann"), Trial.State.Paid(start + 13.days))
    runtime.advance(1.day)
    runtime.send(Trial("bob", Pay))
    assertEquals(runtime.state(Trial, "bob"), Trial.State.Closed)
  }

  test("a scheduled command reads the time at which it runs, which is exactly the one that it was scheduled for") {
    val runtime = TestRuntime(Library)
    runtime.advance(1.day)
    runtime.send(Loan("emma", Lend))
    runtime.advance(100.days)
    assertEquals(runtime.state(Loan, "emma").remindedAt, Some(start + 15.days))
  }

  test("a view and its guards read the time of the command that emitted the event, whether its aggregate keeps a history or not") {
    val runtime = TestRuntime(Timelines)
    runtime.advance(1.hour)
    runtime.send(Points("ann", Points.Command.Earn(1)))
    runtime.send(Referral("ann", Referral.Command.Refer(List("bob"))))
    runtime.advance(1.day)
    runtime.send(Points("ann", Points.Command.Earn(1)))
    assertEquals(
      runtime.read(Timeline("ann")),
      List(("early points", start + 1.hour), ("referral", start + 1.hour), ("points", start + 1.day + 1.hour))
    )
  }

  test("exploration gives every command the same time, so it doesn't reach what needs time to pass") {
    assertEquals(
      Trial.explore().summary,
      "Trial a: reached 3 states with the supplied samples. No new states after 2 commands. Never reached: state Closed, Running --Pay--> Closed."
    )
  }
}
