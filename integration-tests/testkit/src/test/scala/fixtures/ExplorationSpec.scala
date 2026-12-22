package fixtures

import crucible.Aggregate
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

  test("exploring an aggregate fails with what a command throws, after the commands that led to it") {
    assertEquals(
      Meter.explore().failure,
      Some(
        """|Meter a fails with java.lang.IllegalStateException: full after 2 commands:
           |     0
           |  1. Add → 1
           |  2. Add""".stripMargin
      )
    )
    assertEquals(intercept[AssertionError](Meter.check()).getCause.getMessage, "full")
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

  test("states with the same hash keep the first shortest path, even when a rejected command changed the state") {
    given Sample[Int] = Sample(1, 2)
    assertEquals(
      CounterWithCollisions.explore().failure,
      Some(
        """|CounterWithCollisions a breaks "three is final" after 3 commands:
           |     State(0)
           |  1. Add(1) → State(1)
           |  2. Add(2) → State(3)
           |  3. Add(1) → State(4)""".stripMargin
      )
    )
  }

  test("given samples replace the derived ones") {
    given Sample[Int] = Sample(3, -2)
    assertEquals(Stock.explore().failure.flatMap(_.linesIterator.toList.lastOption), Some("  1. Restock(-2) → State(-2)"))
  }

  test("exploring a state machine reports the states and transitions that the samples never reached") {
    assertNoDiff(
      Order.explore(upTo = 2).summary,
      """|Order a: reached 27 states with the supplied samples within 2 commands. Never reached: state Paid, state Shipped, state Delivered, state Refunded, Placed --Pay--> Paid, Placed --Cancel--> Cancelled, Paid --Ship--> Shipped, Paid --Refund--> Refunded, Paid --Refund--> Paid, Shipped --Deliver--> Delivered.
         |  Warning: it stopped at the limit of 2 commands in a row, so it may have missed a broken rule. A higher upTo goes further.
         |""".stripMargin
    )
  }

  test("exploring ends when no command leads to a new state") {
    assertEquals(Review.explore().summary, "Review 0: reached 5 states with the supplied samples. No new states after 2 commands.")
  }

  test("exploring goes through all the states that the samples reach, even after many commands") {
    given Sample[Int] = Sample(1, 100)
    assertEquals(Job.explore().summary, "Job a: reached 204 states with the supplied samples. No new states after 101 commands.")
  }

  test("exploring warns when it stops after 10,000 commands in a row, and a check then passes") {
    assertNoDiff(
      Job.explore().summary,
      """|Job a: reached 20201 states with the supplied samples within 10000 commands.
         |  Warning: it stopped at the limit of 10000 commands in a row, so it may have missed a broken rule. A higher upTo goes further.
         |""".stripMargin
    )
    Job.check()
    Jobs.check()
  }

  test("an exploration is complete unless a limit or a failure stopped it") {
    assert(Review.explore().isComplete)
    assert(!Review.explore(upTo = 1).isComplete)
    assert(!Stock.explore().isComplete)
  }

  test("a command that takes a duration is explored with the samples of durations") {
    assertEquals(
      Reminder.explore(upTo = 2).summary.linesIterator.next(),
      "Reminder a: reached 10 states with the supplied samples within 2 commands."
    )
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
      compileErrors("def verify[G <: crucible.Decider](model: crucible.Model[G, ?]) = model.check()"),
      """|error: The aggregates of the model are unknown here, since its type lists G, which isn't an object: explore or check a model whose type lists the objects of its aggregates.
         |      compileErrors("def verify[G <: crucible.Decider](model: crucible.Model[G, ?]) = model.check()"),
         |                   ^
         |""".stripMargin
    )
    val one = compileErrors("def verify(one: crucible.Decider) = crucible.Model(one).check()")
    assert(one.contains("since its type lists one, which isn't an object"), one)
  }

  test("the samples of a specialized sealed type leave out the cases that it can't have") {
    assertEquals(Sample.of[Choice[String]].values, List(Choice.Text("a"), Choice.Text("b"), Choice.Both("a"), Choice.Both("b")))
  }

  test("the samples of a case class leave out the values that its constructor refuses") {
    assertEquals(Sample.of[Positive].first, Positive(1, 1, 1, 1, 0, 0, 0))
  }

  test("each field of a case class has several samples, even after fields that have many") {
    assertEquals(Sample.of[Parcel].values.map(_.weight).distinct, List(1, 2))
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

  test("exploring warns when it stops at ten million states") {
    val random        = new scala.util.Random(1)
    given Sample[Int] = Sample(0, List.fill(63)(random.nextInt(1 << 28))*)
    val exploration   = Stock.explore()
    assert(!exploration.isComplete)
    assertNoDiff(
      exploration.summary,
      """|Stock a: reached 10032280 states with the supplied samples within 5 commands.
         |  Warning: it stopped at the limit of 10000000 states, so it may have missed a broken rule. Fewer samples go further.
         |""".stripMargin
    )
  }
}

object CounterWithCollisions extends Aggregate[String, Unit] {
  final case class State(value: Int) {
    override def hashCode(): Int = 0
    def add(n: Int): State       = State(value + n)
  }
  type Event = Int
  enum Command[+E, +A]               {
    case Reject      extends Command[Unit, Unit]
    case Add(n: Int) extends Command[Nothing, Unit]
  }
  def initial = State(0)
  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Reject =>
      update(_.add(10))
      emit(10)
      fail(())
    case Command.Add(n) => update(_.add(n))
  }
  override val invariants                                = List(
    onCommand("three is final")(_ => before.value != 3),
    onCommand("no events")(_ => events.isEmpty)
  )
}

object Meter extends Aggregate[String, Unit] {
  type State = Int

  enum Command[+E, +A] {
    case Add extends Command[Nothing, Unit]
  }

  def initial: State = 0

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Add => if (state == 1) throw new IllegalStateException("full") else update(_ + 1)
  }
}

final case class Positive(a: Int, b: Int, c: Int, d: Int, e: Int, f: Int, g: Int) {
  require(List(a, b, c, d).forall(_ > 0))
}

final case class Box(width: Int, height: Int, depth: Int)

final case class Parcel(first: Box, second: Box, count: Int, weight: Int) {
  require(count > 0 && weight > 0)
}

enum Choice[A] {
  case Text(value: String)         extends Choice[String]
  case At(time: java.time.Instant) extends Choice[Int]
  case Both[B](value: B)           extends Choice[B]
}
