package puredomain.compile

import Snippets.{lineOf, machine, Error}

class EventsSpec extends CompileSuite {

  private def eventSourcedAggregate(decide: String): String = Snippets.aggregate(
    decide = decide,
    parent = "EventSourced",
    members =
      "enum Event { case Added(amount: Int) }\n  def evolve(state: State, event: Event): State = event match { case Event.Added(amount) => state.add(amount) }"
  )

  private def view(fold: String, value: String = "Int", initial: String = "0"): String =
    Snippets.aggregate(decide = "emit(Event.Added(amount)); state.value", members = "enum Event { case Added(amount: Int) }") +
      s"""
         |object Totals extends View[String, $value] {
         |  def initial = $initial
         |
         |  val on = from(Counter) {
         |    case (counter, Counter.Event.Added(amount)) => $fold
         |  }
         |}
         |""".stripMargin

  test("an event-sourced aggregate emits events and can't set its state") {
    assertCompiles(eventSourcedAggregate("emit(Event.Added(amount)); state.value"))
    val code     = eventSourcedAggregate("update(_.add(amount)); state.value")
    assertErrors(code, Error(lineOf(code, "update("), "Not found: update"))
    val sourcing = eventSourcedAggregate("summon[purelogic.EventSourcing[Event, State, Nothing]]; state.value")
    assertErrors(
      sourcing,
      Error(
        lineOf(sourcing, "summon["),
        "No given instance of type purelogic.EventSourcing[snippet.Counter.Event, snippet.Counter.State, Nothing] was found for parameter x of method summon in object Predef"
      )
    )
  }

  test("time is only read inside the cases of a view's from") {
    val folded = view("update(counter)(_ + time.getNano)")
    assertCompiles(folded)
    val code   = folded.replace("def initial = 0", "def initial = time.getNano")
    assertErrors(code, Error(lineOf(code, "time.getNano"), "time is that of an event, so it can only be read inside the cases of a view's from."))
  }

  test("eventId is only read inside the cases of a view's from") {
    val folded = view("update(counter + eventId.value)(_ + amount)")
    assertCompiles(folded)
    val code   = folded.replace("def initial = 0", "def initial = eventId.value.length")
    assertErrors(
      code,
      Error(lineOf(code, "eventId.value.length"), "eventId is that of an event, so it can only be read inside the cases of a view's from.")
    )
  }

  test("time and eventId aren't read inside the cases of a view's fromState") {
    def filled(fold: String) =
      view("update(counter)(_ + amount)").replace(
        "  val on =",
        s"  override val fill = fromState(Counter) { case (counter, state) => $fold }\n\n  val on ="
      )
    assertCompiles(filled("update(counter)(_ + state.value)"))
    val timed                = filled("update(counter)(_ + time.getNano)")
    assertErrors(timed, Error(lineOf(timed, "time.getNano"), "time is that of an event, so it can only be read inside the cases of a view's from."))
    val named                = filled("update(counter)(_ + eventId.value.length)")
    assertErrors(
      named,
      Error(lineOf(named, "eventId.value"), "eventId is that of an event, so it can only be read inside the cases of a view's from.")
    )
  }

  test("a view isn't filled from the states of an event-sourced aggregate, which has a history") {
    val code = eventSourcedAggregate("emit(Event.Added(amount)); state.value") +
      """
        |object Totals extends View[String, Int] {
        |  def initial = 0
        |
        |  override val fill = fromState(Counter) { case _ => () }
        |
        |  val on = from(Counter) { case (counter, Counter.Event.Added(amount)) => update(counter)(_ + amount) }
        |}
        |""".stripMargin
    assertCompiles(code.replace("  override val fill = fromState(Counter) { case _ => () }", ""))
    assertErrors(code, Error(lineOf(code, "fromState("), "Found:    snippet.Counter.type\nRequired: puredomain.StateKeeper"))
  }

  test("only a view whose keys are pairs has groups of keys") {
    val code = view("update(counter)(_ + amount)") + "object Lists { def all = Totals.newest(1); def some = Totals.of(\"a\").newest(1) }"
    assertErrors(code, Error(lineOf(code, "Totals.of("), "value of is not a member of object snippet.Totals - did you mean Totals.on?"))
  }

  test("a fold can't capture update in a view's value") {
    val code = view("update(counter)(_ => Some(() => update(counter)(_ => None)))", value = "Option[() -> Unit]", initial = "None")
    assertErrors(
      code,
      Error(
        lineOf(code, "update(counter)"),
        "Found:    Some[() ->{changes} Unit]\nRequired: Option[() -> Unit]\n\nNote that capability `changes` cannot flow into capture set {}."
      )
    )
  }

  test("emit is only called inside a command or a transition") {
    val message   = "emit can only be called inside a command, a transition or a method returning Decide."
    val members   = "enum Event { case Started }\n  private def start: Rule[Nothing] = emit(Event.Started)"
    val aggregate = Snippets.aggregate(members = members)
    assertErrors(aggregate, Error(lineOf(aggregate, "def start"), message + writerHint))
    val evolution = eventSourcedAggregate("state.value").replace("=> state.add(amount) }", "=> emit(event); state.add(amount) }")
    assertErrors(evolution, Error(lineOf(evolution, "emit(event)"), message))
  }

  test("a guard or a pattern can't emit an event") {
    val code    = machine(
      transitions = "case Idle if { emit(Event.Started); true } => { case Start => Playing(0) }\n    case Playing(at) => { case Stop => Done }",
      members = "enum Event { case Started }"
    )
    assertErrors(code, Error(lineOf(code, "case Idle if"), guardError))
    val pattern = machine(
      transitions = "case Idle => { case Start => Playing(0) }\n    case Playing(Emits()) => { case Stop => Done }",
      members =
        "enum Event { case Started }\n  private object Emits { def unapply(at: Int)(using purelogic.Writer[Event]): Boolean = { emit(Event.Started); true } }"
    )
    assertErrors(pattern, Error(lineOf(pattern, "case Playing(Emits())"), guardError.replace("A guard", "A pattern")))
  }

  private def counterAndDelivery(decide: String = "emit(Event.Added(amount))"): String =
    Snippets.aggregate(decide = s"$decide; state.value", members = "enum Event { case Added(amount: Int) }") +
      s"""
         |object Delivery extends StateMachine[String, Unit] {
         |  enum State { case Waiting; case Packed }
         |  enum Event { case Packed(parcels: Int) }
         |  enum Command { case Pack }
         |  val machine = states(State.Waiting) {
         |    case State.Waiting => { case Command.Pack => emit(Event.Packed(1)); State.Packed }
         |  }
         |}
         |""".stripMargin

  test("an aggregate emits only its own events, through its own emit") {
    assertCompiles(counterAndDelivery())
    val foreign = counterAndDelivery("emit(Delivery.Event.Packed(1))")
    assertErrors(foreign, Error(lineOf(foreign, "emit(Delivery"), "Found:    snippet.Delivery.Event.Packed\nRequired: snippet.Counter.Event"))
    val other   = counterAndDelivery("Delivery.emit(Delivery.Event.Packed(1))")
    assertErrors(
      other,
      Error(
        lineOf(other, "Delivery.emit"),
        "method emit in trait StateKeeper cannot be accessed as a member of snippet.Delivery.type from object Counter.\n  protected method emit can only be accessed from object Counter in package snippet."
      )
    )
  }

  test("an event-sourced aggregate can't emit through another one's emit, even with the same types") {
    val code = eventSourcedAggregate("Down.emit(Event.Added(amount)); state.value") +
      """
        |object Down extends EventSourced[String, Unit] {
        |  type State = Counter.State
        |  type Event = Counter.Event
        |  enum Command[+E, +A] { case Add extends Command[Nothing, Unit] }
        |  def initial = Counter.State(0)
        |  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match { case Command.Add => () }
        |  def evolve(state: State, event: Event): State = state
        |}
        |""".stripMargin
    assertErrors(
      code,
      Error(
        lineOf(code, "Down.emit("),
        "method emit in trait EventSourced cannot be accessed as a member of snippet.Down.type from object Counter.\n  protected method emit can only be accessed from object Counter in package snippet."
      )
    )
  }
}
