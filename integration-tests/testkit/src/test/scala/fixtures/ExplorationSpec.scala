package fixtures

import crucible.testkit.*

class ExplorationSpec extends munit.FunSuite {

  test("exploring an aggregate fails with the shortest sequence of commands that breaks a rule") {
    assertEquals(
      Stock.explore().failure,
      Some(
        """|Stock a breaks "the stock is never negative" after 1 command:
           |     State(0)
           |  1. Restock(-1) → State(-1)""".stripMargin
      )
    )
  }

  test("exploring a state machine fails with the shortest sequence of commands that breaks a rule") {
    assertEquals(
      Gift.explore().failure,
      Some(
        """|Gift a breaks "a loaded card has a positive balance" after 2 commands:
           |     Blank
           |  1. Load(1) → Loaded(1)
           |  2. Spend(2) → Loaded(-1)""".stripMargin
      )
    )
  }

  test("exploring an event-sourced aggregate fails with the shortest sequence of commands that breaks a rule") {
    assertEquals(
      Points.explore().failure,
      Some(
        """|Points a breaks "the balance is never negative" after 1 command:
           |     State(0)
           |  1. Earn(-1) → State(-1)""".stripMargin
      )
    )
  }

  test("exploring an aggregate fails with what a rule throws") {
    assertEquals(
      Seat.explore().failure,
      Some(
        """|Seat 0 breaks "only a held seat is released" (java.util.NoSuchElementException: None.get) after 1 command:
           |     State(None)
           |  1. Release → State(None)""".stripMargin
      )
    )
  }

  test("each command is sent by each caller, two by default, and a trace shows who sent each command") {
    assertEquals(
      Room.explore().failure,
      Some(
        """|Room 0 breaks "a booked room keeps its guest" after 2 commands:
           |     State(None)
           |  1. Guest(a): Book → State(Some(a))
           |  2. Guest(b): Book → State(Some(b))""".stripMargin
      )
    )
  }

  test("given samples replace the derived ones") {
    given Sample[Int] = Sample(3, -2)
    assertEquals(Stock.explore().failure.flatMap(_.linesIterator.toList.lastOption), Some("  1. Restock(-2) → State(-2)"))
  }

  test(
    "exploring reports the states that the samples reached within its bound, and for a state machine the states and transitions it never reached"
  ) {
    assertEquals(
      Job.explore(),
      Exploration(
        "Job a: reached 44 states with the supplied samples within 8 commands. Never reached: state Finished, Running --Advance--> Finished.",
        None
      )
    )
    assertEquals(
      Order.explore(upTo = 2).summary,
      "Order a: reached 27 states with the supplied samples within 2 commands. Never reached: state Paid, state Shipped, state Delivered, state Refunded, Placed --Pay--> Paid, Placed --Cancel--> Cancelled, Paid --Ship--> Shipped, Paid --Refund--> Refunded, Paid --Refund--> Paid, Shipped --Deliver--> Delivered."
    )
  }

  test("exploring reports when the samples reach no new states within its bound") {
    assertEquals(Review.explore().summary, "Review 0: reached 5 states with the supplied samples. No new states after 2 commands.")
  }

  test("samples that reach further reach what the derived ones never reached") {
    given Sample[Int] = Sample(1, 100)
    assertEquals(Job.explore().summary, "Job a: reached 19 states with the supplied samples within 8 commands.")
  }

  test("a command that takes a duration is explored with the samples of durations") {
    assertEquals(Reminder.explore(upTo = 2).summary, "Reminder a: reached 10 states with the supplied samples within 2 commands.")
  }

  test("exploring a model explores each of its aggregates and state machines, and check fails with what breaks") {
    assertEquals(Wallet.explore().map(_.summary), List("Stock a: fails.", "Gift a: fails."))
    assertNoDiff(
      intercept[AssertionError](Wallet.check(upTo = 1)).getMessage,
      """|Stock a breaks "the stock is never negative" after 1 command:
         |     State(0)
         |  1. Restock(-1) → State(-1)
         |""".stripMargin
    )
  }

  test("a type that exploration can't sample asks for its samples") {
    assertNoDiff(
      compileErrors("Sample.of[java.time.Instant]"),
      """|error: No samples of Instant: derive them from an enum, a sealed trait or a case class, or give them with given Sample[Instant] = Sample(...).
         |      compileErrors("Sample.of[java.time.Instant]"),
         |                   ^
         |""".stripMargin
    )
  }

  test("a model whose type doesn't list its aggregates can't be explored") {
    assertNoDiff(
      compileErrors("def verify[G <: crucible.Model.Member[Unit]](model: crucible.Model[Unit, G, ?]) = model.check()"),
      """|error: The aggregates of the model are unknown here, since its type lists G, which isn't an object: explore or check a model whose type lists the objects of its aggregates.
         |      compileErrors("def verify[G <: crucible.Model.Member[Unit]](model: crucible.Model[Unit, G, ?]) = model.check()"),
         |                   ^
         |""".stripMargin
    )
  }

  test("two given samples of a type are ambiguous") {
    assertNoDiff(
      compileErrors("given one: Sample[Int] = Sample(1); given two: Sample[Int] = Sample(2); Sample.of[Int]"),
      """|error: both given instance two and given instance one match type crucible.testkit.Sample[Int]
         |      compileErrors("given one: Sample[Int] = Sample(1); given two: Sample[Int] = Sample(2); Sample.of[Int]"),
         |                   ^
         |""".stripMargin
    )
  }
}
