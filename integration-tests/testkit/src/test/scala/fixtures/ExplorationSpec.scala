package fixtures

import java.time.{Instant, LocalDate}
import java.util.UUID

import puredomain.*
import puredomain.testkit.*

class ExplorationSpec extends munit.FunSuite {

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

  test("an aggregate whose id is an opaque type is explored with the given samples of the id") {
    given Sample[LockerId.Type] = Sample(LockerId("L1"))
    assertEquals(Locker.explore().summary, "Locker L1: reached 2 states with the supplied samples. No new states after 1 command.")
  }

  test("exploring finds a number that overflows") {
    assertEquals(
      Wheel.explore().failure,
      Some(
        """|Wheel a breaks "the wheel never goes back" after 2 commands:
           |     State(0)
           |  1. Turn(1) → State(1)
           |  2. Turn(9223372036854775807) → State(-9223372036854775808)""".stripMargin
      )
    )
  }

  test("exploring finds the limits of a number inside an option, a list and a case class whose constructor refuses some values") {
    assertEquals(
      Bill.explore().failure,
      Some(
        """|Bill a breaks "a bill is at most 1000" after 2 commands:
           |     State(0)
           |  1. Add(Some(List(Price(1)))) → State(1)
           |  2. Add(Some(List(Price(1000)))) → State(1001)""".stripMargin
      )
    )
  }

  test("exploring finds the limits of a command whose constructor refuses all the usual numbers, and that a single context can send") {
    assertEquals(
      Rental.explore().failure,
      Some(
        """|Rental a breaks "a deposit is at most 500" after 1 command:
           |     0
           |  1. Staff(true,false): Rent(Period(10,17,33,65),1000) → 1000""".stripMargin
      )
    )
  }

  test("exploring finds a rule that breaks with three values together") {
    assertEquals(
      Shipment.explore().failure,
      Some(
        """|Shipment a breaks "an express shipment that is insured goes abroad" after 1 command:
           |     false
           |  1. Send(true,true,false) → true""".stripMargin
      )
    )
  }

  test("exploring goes to the end of a process whose commands have many fields") {
    assertEquals(
      Survey.explore().failure.flatMap(_.linesIterator.nextOption()),
      Some("Survey a breaks \"a survey has at most 5 answers\" after 6 commands:")
    )
  }

  test("exploring sends a time in the future") {
    assertEquals(
      Reservation.explore().failure,
      Some(
        """|Reservation a breaks "a reservation is at least an hour ahead" after 1 command:
           |     None
           |  1. Reserve(1970-01-01T00:01:00Z) → Some(1970-01-01T00:01:00Z)""".stripMargin
      )
    )
  }

  test("exploring fails when a rule breaks with every number that a command accepts, which shows the smallest one, or only with some of them") {
    assertEquals(
      WeakFerry.explore().failure,
      Some(
        """|WeakFerry a breaks "the ferry floats" after 1 command:
           |     0
           |  1. Board(10) → 10""".stripMargin
      )
    )
    assertEquals(
      OddFerry.explore().failure,
      Some(
        """|OddFerry a breaks "the ferry floats" after 1 command:
           |     0
           |  1. Board(32) → 32""".stripMargin
      )
    )
  }

  test("exploring stops at the first number that fills the memory") {
    assertEquals(
      Printer.explore().failure,
      Some(
        """|Printer a fails with java.lang.OutOfMemoryError: too many tickets after 1 command:
           |     0
           |  1. Print(1024)""".stripMargin
      )
    )
    assertEquals(
      Gallery.explore().failure,
      Some(
        """|Gallery a fails with java.lang.OutOfMemoryError: too many pixels after 1 command:
           |     0
           |  1. Hang(Picture(1)) with 1024""".stripMargin
      )
    )
  }

  test("exploring changes the text and the UUID of a command together when neither can be used twice, and reports the shortest sequence") {
    assertEquals(
      Crate.explore().failure,
      Some(
        """|Crate a breaks "a crate holds at most 100 items" after 4 commands:
           |     State(Map(),Set())
           |  1. Add(a,00000000-0000-0000-0000-000000000001,30) → State(Map(a -> 30),Set(00000000-0000-0000-0000-000000000001))
           |  2. Add(b,00000000-0000-0000-0000-000000000002,30) → State(Map(a -> 30, b -> 30),Set(00000000-0000-0000-0000-000000000001, 00000000-0000-0000-0000-000000000002))
           |  3. Add(c,00000000-0000-0000-0000-000000000003,30) → State(Map(a -> 30, b -> 30, c -> 30),Set(00000000-0000-0000-0000-000000000001, 00000000-0000-0000-0000-000000000002, 00000000-0000-0000-0000-000000000003))
           |  4. Add(d,00000000-0000-0000-0000-000000000004,30) → State(Map(a -> 30, b -> 30, c -> 30, d -> 30),Set(00000000-0000-0000-0000-000000000001, 00000000-0000-0000-0000-000000000002, 00000000-0000-0000-0000-000000000003, 00000000-0000-0000-0000-000000000004))""".stripMargin
      )
    )
  }

  test("exploring repeats a command with new ids from a later state when the commands and contexts have many samples") {
    assertEquals(
      Course.explore().failure,
      Some(
        """|Course a breaks "a course never has more students than its capacity" after 6 commands:
           |     State(,0,false,Set())
           |  1. Student(a,a,0,false,false): Create(a,a,a,a,3,1) → State(a,3,false,Set())
           |  2. Student(a,a,0,false,false): Publish → State(a,3,true,Set())
           |  3. Student(a,a,0,true,false): Enroll → State(a,3,true,Set(a))
           |  4. Student(b,a,0,true,false): Enroll → State(a,3,true,Set(a, b))
           |  5. Student(c,a,0,true,false): Enroll → State(a,3,true,Set(a, b, c))
           |  6. Student(d,a,0,true,false): Enroll → State(a,3,true,Set(a, b, c, d))""".stripMargin
      )
    )
  }

  test("exploring finds a rule that breaks with four different texts") {
    assertEquals(
      Relay.explore().failure,
      Some(
        """|Relay a breaks "a relay has at most 3 runners" after 4 commands:
           |     List()
           |  1. Pass(a,a) → List(a)
           |  2. Pass(a,b) → List(b, a)
           |  3. Pass(b,c) → List(c, b, a)
           |  4. Pass(c,d) → List(d, c, b, a)""".stripMargin
      )
    )
  }

  test("exploring finds a rule that breaks with an empty text") {
    assertEquals(
      Badge.explore().failure,
      Some(
        """|Badge a breaks "a badge has a name" after 1 command:
           |     0
           |  1. Print() → 1""".stripMargin
      )
    )
  }

  test("exploring finds a rule that breaks with the same element twice") {
    assertEquals(
      Cart.explore().failure,
      Some(
        """|Cart a breaks "every item is in the cart" after 1 command:
           |     Map()
           |  1. Fill(List(Line(a,1), Line(a,1))) → Map(a -> 1)""".stripMargin
      )
    )
  }

  test("exploring sends the other commands after each new text") {
    assertEquals(
      Mailbag.explore().failure,
      Some(
        """|Mailbag a breaks "a mailbag is sent with at most 5 letters" after 7 commands:
           |     State(Set(),Set())
           |  1. a: Add(a) → State(Set(),Set(a))
           |  2. a: Add(b) → State(Set(),Set(a, b))
           |  3. a: Add(c) → State(Set(),Set(a, b, c))
           |  4. a: Add(d) → State(Set(),Set(a, b, c, d))
           |  5. a: Add(e) → State(Set(),HashSet(e, a, b, c, d))
           |  6. a: Add(f) → State(Set(),HashSet(e, f, a, b, c, d))
           |  7. a: Send → State(Set(),Set())""".stripMargin
      )
    )
  }

  test("exploring to the end with a limit smaller than the number of steps is complete") {
    given Sample[Period]     = Sample(Period(10, 11, 12, 13))
    given Sample[BigDecimal] = Sample(0)
    assertEquals(
      Rental.explore(maxStates = 1).summary,
      "Rental a: reached 1 state with the supplied samples. No new states after 0 commands. Never accepted: Rent."
    )
  }

  test("exploring only sends the given samples of a number") {
    given Sample[Int] = Sample(1, 9)
    assertEquals(
      WeakFerry.explore().summary,
      "WeakFerry a: reached 1 state with the supplied samples. No new states after 0 commands. Never accepted: Board."
    )
  }

  test("exploring reports a command that was never accepted, even if one of another group has its name") {
    assertEquals(
      Basket.explore().summary,
      "Basket a: reached 2 states with the supplied samples. No new states after 1 command. Never accepted: Add."
    )
  }

  test("exploring a state machine reports the states and transitions that the samples never reached") {
    assertNoDiff(
      Order.explore(maxStates = 20).summary,
      """|Order a: reached 25 states with the supplied samples within 2 commands. Never reached: state Paid, state Shipped, state Delivered, state Refunded, Placed --Pay--> Paid, Placed --Cancel--> Cancelled, Paid --Ship--> Shipped, Paid --Refund--> Refunded, Paid --Refund--> Paid, Shipped --Deliver--> Delivered.
         |  Warning: the limit of 20 states stopped it early, so it may have missed a broken rule. A higher maxStates or fewer samples go further.
         |""".stripMargin
    )
  }

  test("exploring a state machine reports once a transition that several of its cases make") {
    given Sample[Review.Command] = Sample(Review.Command.Publish)
    assertEquals(
      Review.explore().summary,
      "Review 0: reached 1 state with the supplied samples. No new states after 0 commands. Never reached: state In review, state On hold: legal, state Published, Draft --Submit--> In review, In review --Hold--> On hold: legal, In review --Publish--> Published, On hold: legal --Publish--> Published."
    )
  }

  test("exploring ends when no command leads to a new state") {
    assertEquals(Review.explore().summary, "Review 0: reached 7 states with the supplied samples. No new states after 2 commands.")
  }

  test("exploring goes through all the states that the samples reach, even after many commands") {
    given Sample[Int] = Sample(1, 100)
    assertEquals(Job.explore().summary, "Job a: reached 207 states with the supplied samples. No new states after 101 commands.")
  }

  test("exploring warns when it stops at the limit of states, and a check then passes") {
    assertNoDiff(
      Job.explore(maxStates = 1000).summary,
      """|Job a: reached 339 states with the supplied samples within 35 commands.
         |  Warning: the limit of 1000 states stopped it early, so it may have missed a broken rule. A higher maxStates or fewer samples go further.
         |""".stripMargin
    )
    Job.check(maxStates = 1000)
    Jobs.check(maxStates = 1000)
  }

  test("an exploration is complete unless the limit or a failure stopped it") {
    assert(Review.explore().isComplete)
    assert(Review.explore(maxStates = 18).isComplete)
    assert(!Review.explore(maxStates = 17).isComplete)
    assert(!Stock.explore().isComplete)
  }

  test("a command that takes a duration is explored with the samples of durations") {
    assertEquals(
      Reminder.explore(maxStates = 9).summary.linesIterator.next(),
      "Reminder a: reached 6 states with the supplied samples within 1 command."
    )
  }

  test("exploring a model explores each of its aggregates and state machines, and check fails with what breaks") {
    assertEquals(Wallet.explore().map(_.summary), List("Stock a: fails.", "Gift a: fails."))
    assertNoDiff(
      intercept[AssertionError](Wallet.check(maxStates = 1)).getMessage,
      """|Stock a breaks "the stock is never negative" after 1 command:
         |     State(0)
         |  1. Restock(-1) → State(-1)
         |Gift a breaks "a loaded card has a positive balance" after 2 commands:
         |     Blank
         |  1. Load(1) → Loaded(1)
         |  2. Spend(2) → Loaded(-1)
         |""".stripMargin
    )
  }

  test("decimal numbers, a date and a UUID have samples") {
    assertEquals(Sample.of[BigDecimal].values, List[BigDecimal](0, 1, 2, -1, 0.5))
    assertEquals(Sample.of[Double].values, List(0, 1, 2, -1, 0.5))
    assertEquals(Sample.of[LocalDate].values.map(_.toString), List("1970-01-01", "1970-01-02", "1969-12-31"))
    assertEquals(Sample.of[UUID].values, List(1, 2, 3, 4, 0).map(new UUID(0, _)))
  }

  test("the samples of a collection are the empty one, each sample of its elements, and the second one twice if the collection can have it") {
    assertEquals(Sample.of[List[Boolean]].values, List(Nil, List(false), List(true), List(true, true)))
    assertEquals(Sample.of[Vector[Boolean]].values, List(Vector(), Vector(false), Vector(true), Vector(true, true)))
    assertEquals(Sample.of[Seq[Boolean]].values, List(Seq(), Seq(false), Seq(true), Seq(true, true)))
    assertEquals(Sample.of[List[List[Unit]]].values, List(Nil, List(Nil), List(List(())), List(List(()), List(())), List(List((), ()))))
    assertEquals(Sample.of[List[Unit]].values, List(Nil, List(()), List((), ())))
    assertEquals(Sample.of[Set[Boolean]].values, List(Set(), Set(false), Set(true)))
    assertEquals(
      Sample.of[Map[Boolean, Boolean]].values.toSet,
      Set(Map(), Map(false -> false), Map(false -> true), Map(true -> false), Map(true -> true))
    )
  }

  test("a type that exploration can't sample asks for its samples") {
    assertNoDiff(
      compileErrors("Sample.of[java.time.LocalTime]"),
      """|error: No samples of LocalTime: derive them from an enum, a sealed trait or a case class, or give them with given Sample[LocalTime] = Sample(...).
         |      compileErrors("Sample.of[java.time.LocalTime]"),
         |                   ^
         |""".stripMargin
    )
  }

  test("a model whose type doesn't list its aggregates can't be explored") {
    assertNoDiff(
      compileErrors("def verify[G <: puredomain.Decider](model: puredomain.Model[G, ?]) = model.check()"),
      """|error: The aggregates of the model are unknown here, since its type lists G, which isn't an object: explore or check a model whose type lists the objects of its aggregates.
         |      compileErrors("def verify[G <: puredomain.Decider](model: puredomain.Model[G, ?]) = model.check()"),
         |                   ^
         |""".stripMargin
    )
    val one = compileErrors("def verify(one: puredomain.Decider) = puredomain.Model(one).check()")
    assert(one.contains("since its type lists one, which isn't an object"), one)
  }

  test("the samples of a specialized sealed type leave out the cases that it can't have") {
    val texts = List("a", "b", "c", "d", "")
    assertEquals(Sample.of[Choice[String]].values, texts.map(Choice.Text(_)) ++ texts.map(Choice.Both(_)))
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
      """|error: both given instance two and given instance one match type puredomain.testkit.Sample[Int]
         |      compileErrors("given one: Sample[Int] = Sample(1); given two: Sample[Int] = Sample(2); Sample.of[Int]"),
         |                   ^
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

object Wheel extends Aggregate[String, Unit] {
  final case class State(degrees: Long) {
    def turn(more: Long): State = State(degrees + more)
  }

  enum Command[+E, +A] {
    case Turn(degrees: Long) extends Command[Unit, Unit]
  }

  def initial: State = State(0)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Turn(degrees) =>
      ensure(degrees > 0, ())
      update(_.turn(degrees))
  }

  override val invariants = List(
    onCommand("the wheel never goes back")(_ => after.degrees >= before.degrees)
  )
}

object LockerId {
  opaque type Type = String
  def apply(value: String): Type = value
}

object Locker extends Aggregate[LockerId.Type, Unit] {
  type State = Boolean

  enum Command[+E, +A] {
    case Close extends Command[Nothing, Unit]
  }

  def initial: State = false

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Close => update(_ => true)
  }
}

object Shipment extends Aggregate[String, Unit] {
  type State = Boolean

  enum Command[+E, +A] {
    case Send(express: Boolean, insured: Boolean, abroad: Boolean) extends Command[Nothing, Unit]
  }

  def initial: State = false

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Send(_, _, _) => update(_ => true)
  }

  override val invariants = List(
    onCommand("an express shipment that is insured goes abroad") { case Command.Send(true, true, abroad) => abroad }
  )
}

object Survey extends Aggregate[String, Unit] {
  enum Mood {
    case Happy, Neutral, Sad
  }

  final case class Answer(mood: Mood, isPublic: Boolean, isShort: Boolean)

  type State = List[Answer]

  enum Command[+E, +A] {
    case Reply(answer: Answer) extends Command[Nothing, Unit]
  }

  def initial: State = Nil

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Reply(answer) => update(answer :: _)
  }

  override val invariants = List(
    onState("a survey has at most 5 answers")(_.size <= 5)
  )
}

object Reservation extends Aggregate[String, Unit] {
  type State = Option[Instant]

  enum Command[+E, +A] {
    case Reserve(at: Instant) extends Command[Unit, Unit]
  }

  def initial: State = None

  // It deliberately accepts any time after the current one, even a minute later.
  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Reserve(at) =>
      ensure(at > now, ())
      update(_ => Some(at))
  }

  override val invariants = List(
    onCommand("a reservation is at least an hour ahead") { case Command.Reserve(at) => at >= now + 1.hour }
  )
}

abstract class Ferry(breaks: Range) extends Aggregate[String, Unit] {
  type State = Int

  enum Command[+E, +A] {
    case Board(cars: Int) extends Command[Unit, Unit]
  }

  def initial: State = 0

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Board(cars) =>
      ensure(cars >= 10 && cars <= 100, ())
      update(_ + cars)
  }

  override val invariants = List(
    onCommand("the ferry floats") { case Command.Board(cars) => !breaks.contains(cars) }
  )
}

object WeakFerry extends Ferry(10 to 100)
object OddFerry  extends Ferry(30 to 40)

object Printer extends Aggregate[String, Unit] {
  type State = Int

  enum Command[+E, +A] {
    case Print(tickets: Int) extends Command[Unit, Unit]
  }

  def initial: State = 0

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Print(tickets) =>
      ensure(tickets > 0, ())
      if (tickets > 1000) throw new OutOfMemoryError("too many tickets")
      update(_ => tickets)
  }
}

final case class Period(from: Int, to: Int, pickup: Int, dropoff: Int) {
  require(from >= 10 && from < to && to < pickup && pickup < dropoff)
}

final case class Staff(isManager: Boolean, isAway: Boolean)

object Rental extends Aggregate[String, Staff] {
  type State = BigDecimal

  enum Command[+E, +A] {
    case Rent(period: Period, deposit: BigDecimal) extends Command[Unit, Unit]
  }

  def initial: State = 0

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Rent(_, deposit) =>
      ensure(context.isManager && !context.isAway && deposit > 0 && deposit <= 1000, ())
      update(_ => deposit)
  }

  override val invariants = List(
    onState("a deposit is at most 500")(_ <= 500)
  )
}

final case class Picture(pixels: Int) {
  if (pixels > 1000) throw new OutOfMemoryError("too many pixels")
}

object Gallery extends Aggregate[String, Unit] {
  type State = Int

  enum Command[+E, +A] {
    case Hang(picture: Picture) extends Command[Unit, Unit]
  }

  def initial: State = 0

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Hang(picture) => update(_ => picture.pixels)
  }
}

object Basket extends Aggregate[String, Unit] {
  type State = Boolean

  sealed trait Command[+E, +A]
  enum Items[+E, +A]   extends Command[E, A] { case Add extends Items[Nothing, Unit]              }
  enum Coupons[+E, +A] extends Command[E, A] { case Add(code: String) extends Coupons[Unit, Unit] }

  def initial: State = false

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Items.Add         => update(_ => true)
    case Coupons.Add(code) => ensure(code == "WELCOME10", ())
  }
}

object Crate extends Aggregate[String, Unit] {
  final case class State(items: Map[String, Int], labels: Set[UUID]) {
    def add(item: String, label: UUID, quantity: Int): State = State(items.updated(item, quantity), labels + label)
  }

  enum Command[+E, +A] {
    case Add(item: String, label: UUID, quantity: Int) extends Command[Unit, Unit]
  }

  def initial: State = State(Map.empty, Set.empty)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Add(item, label, quantity) =>
      ensure(!state.items.contains(item) && !state.labels(label) && quantity >= 1 && quantity <= 30, ())
      update(_.add(item, label, quantity))
  }

  override val invariants = List(
    onState("a crate holds at most 100 items")(_.items.values.sum <= 100)
  )
}

object Relay extends Aggregate[String, Unit] {
  type State = List[String]

  enum Command[+E, +A] {
    case Pass(from: String, to: String) extends Command[Unit, Unit]
  }

  def initial: State = Nil

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Pass(from, to) =>
      ensure(state.headOption.forall(_ == from) && !state.contains(to), ())
      update(to :: _)
  }

  override val invariants = List(
    onState("a relay has at most 3 runners")(_.size <= 3)
  )
}

object Badge extends Aggregate[String, Unit] {
  type State = Int

  enum Command[+E, +A] {
    case Print(name: String) extends Command[Nothing, Unit]
  }

  def initial: State = 0

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Print(_) => update(_ => 1)
  }

  override val invariants = List(
    onCommand("a badge has a name") { case Command.Print(name) => name.nonEmpty }
  )
}

final case class Line(product: String, quantity: Int)

object Cart extends Aggregate[String, Unit] {
  type State = Map[String, Int]

  enum Command[+E, +A] {
    case Fill(lines: List[Line]) extends Command[Unit, Unit]
  }

  def initial: State = Map.empty

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Fill(lines) =>
      ensure(lines.forall(_.quantity > 0), ())
      update(_ => lines.map(line => line.product -> line.quantity).toMap)
  }

  override val invariants = List(
    onCommand("every item is in the cart") { case Command.Fill(lines) => after.values.sum == lines.map(_.quantity).sum }
  )
}

object Mailbag extends Aggregate[String, String] {
  final case class State(labels: Set[(String, String)], letters: Set[String]) {
    def label(from: String, to: String): State = copy(labels = labels + ((from, to)))
    def add(letter: String): State             = copy(letters = letters + letter)
  }

  enum Command[+E, +A] {
    case Label(from: String, to: String) extends Command[Nothing, Unit]
    case Add(letter: String)             extends Command[Nothing, Unit]
    case Send                            extends Command[Nothing, Unit]
  }

  def initial: State = State(Set.empty, Set.empty)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Label(from, to) => update(_.label(from, to))
    case Command.Add(letter)     => update(_.add(letter))
    case Command.Send            => update(_ => initial)
  }

  override val invariants = List(
    onCommand("a mailbag is sent with at most 5 letters") { case Command.Send => before.letters.size <= 5 }
  )
}

final case class Student(id: String, email: String, unpaidInvoices: Int, isMember: Boolean, isSuspended: Boolean)

object Course extends Aggregate[String, Student] {
  final case class State(title: String, capacity: Int, isOpen: Boolean, students: Set[String]) {
    def create(title: String, capacity: Int): State = copy(title = title, capacity = capacity)
    def open: State                                 = copy(isOpen = true)
    def enroll(student: String): State              = copy(students = students + student)
  }

  enum Command[+E, +A] {
    case Create(title: String, teacher: String, room: String, language: String, capacity: Int, price: Int) extends Command[Unit, Unit]
    case Publish                                                                                           extends Command[Unit, Unit]
    case Enroll                                                                                            extends Command[Unit, Unit]
  }

  def initial: State = State("", 0, false, Set.empty)

  // It deliberately accepts any number of students.
  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Create(title, _, _, _, capacity, price) =>
      ensure(state.capacity == 0 && capacity >= 3 && capacity <= 50 && price >= 1 && price <= 1000, ())
      update(_.create(title, capacity))
    case Command.Publish                                 =>
      ensure(state.capacity > 0, ())
      update(_.open)
    case Command.Enroll                                  =>
      ensure(state.isOpen && context.isMember && !context.isSuspended && context.unpaidInvoices == 0, ())
      update(_.enroll(context.id))
  }

  override val invariants = List(
    onState("a course never has more students than its capacity")(state => state.students.size <= state.capacity)
  )
}

final case class Price(cents: BigInt) {
  require(cents > 0)
}

object Bill extends Aggregate[String, Unit] {
  final case class State(cents: BigInt) {
    def add(prices: List[Price]): State = State(cents + prices.map(_.cents).sum)
  }

  enum Command[+E, +A] {
    case Add(prices: Option[List[Price]]) extends Command[Unit, Unit]
  }

  def initial: State = State(0)

  // It deliberately ignores what the bill has.
  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Add(prices) =>
      ensure(prices.forall(_.forall(_.cents <= 1000)), ())
      update(_.add(prices.getOrElse(Nil)))
  }

  override val invariants = List(
    onState("a bill is at most 1000")(_.cents <= 1000)
  )
}

final case class Positive(a: Int, b: Int, c: Int, d: Int, e: Int, f: Int, g: Int) {
  require(List(a, b, c, d).forall(_ > 0))
}

final case class Box(width: Int, height: Int, depth: Int)

final case class Parcel(first: Box, second: Box, count: Int, weight: Int) {
  require(count > 0 && weight > 0)
}

enum Choice[A] {
  case Text(value: String)          extends Choice[String]
  case On(day: java.time.LocalTime) extends Choice[Int]
  case Both[B](value: B)            extends Choice[B]
}
