package crucible.compile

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

  test("a view's folds are compiled in safe mode") {
    assertCompiles(view("at(counter)(_ + amount)"))
    val code = view("println(amount)")
    assertErrors(
      code,
      Error(lineOf(code, "println"), "Cannot refer to method println in object Predef from safe code since it is tagged @rejectSafe")
    )
  }

  test("time is only read inside the cases of a view's from") {
    val folded = view("at(counter)(_ + time.getNano)")
    assertCompiles(folded)
    val code   = folded.replace("def initial = 0", "def initial = time.getNano")
    assertErrors(code, Error(lineOf(code, "time.getNano"), "time can only be read inside the cases of a view's from."))
  }

  test("a fold can't keep at for later, such as in a view's value") {
    val code = view("at(counter)(_ => Some(() => at(counter)(_ => None)))", value = "Option[() -> Unit]", initial = "None")
    assertErrors(
      code,
      Error(
        lineOf(code, "at(counter)"),
        "Found:    Some[() ->{changes} Unit]\nRequired: Option[() -> Unit]\n\nNote that capability `changes` cannot flow into capture set {}."
      )
    )
  }

  test("emit is only called inside a command or a transition") {
    val message      = "emit can only be called inside a command or a transition."
    val members      = "enum Event { case Started }\n  private def start: Rule[Nothing] = emit(Event.Started)"
    val aggregate    = Snippets.aggregate(members = members)
    assertErrors(aggregate, Error(lineOf(aggregate, "def start"), message + writerHint))
    val stateMachine = machine(members = members)
    assertErrors(stateMachine, Error(lineOf(stateMachine, "def start"), message + writerHint))
    val evolution    = eventSourcedAggregate("state.value").replace("=> state.add(amount) }", "=> emit(event); state.add(amount) }")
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

  private def counterAndDelivery(decide: String = "emit(Event.Added(amount))", pack: String = "emit(Event.Packed(1))"): String =
    Snippets.aggregate(decide = s"$decide; state.value", members = "enum Event { case Added(amount: Int) }") +
      s"""
         |object Delivery extends StateMachine[String, Unit] {
         |  enum State { case Waiting; case Packed }
         |  enum Event { case Packed(parcels: Int) }
         |  enum Command { case Pack }
         |  val machine = states(State.Waiting) {
         |    case State.Waiting => { case Command.Pack => $pack; State.Packed }
         |  }
         |}
         |""".stripMargin

  test("an aggregate or a state machine emits only its own events, through its own emit") {
    assertCompiles(counterAndDelivery())
    val foreign          = counterAndDelivery("emit(Delivery.Event.Packed(1))")
    assertErrors(foreign, Error(lineOf(foreign, "emit(Delivery"), "Found:    snippet.Delivery.Event.Packed\nRequired: snippet.Counter.Event"))
    val other            = counterAndDelivery("Delivery.emit(Delivery.Event.Packed(1))")
    assertErrors(
      other,
      Error(
        lineOf(other, "Delivery.emit"),
        "method emit in trait StateKeeper cannot be accessed as a member of snippet.Delivery.type from object Counter.\n  protected method emit can only be accessed from object Counter in package snippet."
      )
    )
    val foreignInMachine = counterAndDelivery(pack = "emit(Counter.Event.Added(1))")
    assertErrors(
      foreignInMachine,
      Error(lineOf(foreignInMachine, "emit(Counter"), "Found:    snippet.Counter.Event.Added\nRequired: snippet.Delivery.Event")
    )
    val otherInMachine   = counterAndDelivery(pack = "Counter.emit(Counter.Event.Added(1))")
    assertErrors(
      otherInMachine,
      Error(
        lineOf(otherInMachine, "Counter.emit"),
        "method emit in trait StateKeeper cannot be accessed as a member of snippet.Counter.type from object Delivery.\n  protected method emit can only be accessed from object Delivery in package snippet."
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
