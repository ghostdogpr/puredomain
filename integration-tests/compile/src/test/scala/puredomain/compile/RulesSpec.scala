package puredomain.compile

import Snippets.{aggregate, lineOf, machine, Error}

class RulesSpec extends CompileSuite {

  private val rules =
    """case class Full()
      |  private def mustHaveRoom: Rule[Full] = ensure(state.value < 100, Full())
      |  private def mustBeOpen: Rule[Closed] = ensure(context.toString.nonEmpty && id.nonEmpty, Closed())""".stripMargin

  test("a rule calls the rules whose rejections are among its own") {
    assertCompiles(
      aggregate("both; amount", members = s"$rules\n  private def both: Rule[Closed | Full] = { mustBeOpen; mustHaveRoom }")
        .replace("Command[Closed, Int]", "Command[Closed | Full, Int]")
    )
    val full    = unlisted("Counter.Full", "the rejections of the command")
    val rule    = aggregate("amount", members = s"$rules\n  private def both: Rule[Closed] = { mustBeOpen; mustHaveRoom }")
    assertErrors(rule, Error(lineOf(rule, "def both"), full))
    val command = aggregate("mustHaveRoom; amount", members = rules)
    assertErrors(command, Error(lineOf(command, "mustHaveRoom; amount"), full))
  }

  test("a rule that rejects with one case of an error enum names the case's type, since the case is of the enum's type") {
    def jams(ensure: String) = machine(
      transitions = "case Idle => { case Start => jams; Playing(0) }\n    case Playing(at) => { case Stop => Done }",
      members = s"private def jams: Rule[Jammed.type] = $ensure(state != Done && id.nonEmpty, Jammed)"
    )
    assertCompiles(jams("ensure[Jammed.type]"))
    val unnamed              = jams("ensure")
    assertErrors(unnamed, Error(lineOf(unnamed, "def jams"), unlisted("Player.Error", "the Error of this state machine")))
  }

  test("a rule can't update the state") {
    for (change <- List("update(_.add(1))", "updateAndGet(_.add(1)): Unit", "set(State(1))")) {
      val code = aggregate("amount", members = s"private def bump: Rule[Nothing] = $change")
      assertErrors(code, Error(lineOf(code, "def bump"), updateError))
    }
  }

  test("a rule is only called inside a decision") {
    val outside   = aggregate("amount", members = s"$rules\n  def check: Unit = mustBeOpen")
    assertErrors(outside, Error(lineOf(outside, "def check"), readError))
    val invariant = aggregate("amount", members = s"$rules\n  override def invariants = List(onState(\"open\") { case _ => mustBeOpen; true })")
    assertErrors(invariant, Error(lineOf(invariant, "onState"), readError))
  }

  test("a rule or a query can't call a method returning Decide") {
    val bump  = "private def bump: Decide[Nothing, Unit] = update(_.add(1))"
    val added =
      "enum Event { case Added }\n  def evolve(state: State, event: Event) = state.add(1)\n  private def bump: Decide[Nothing, Unit] = emit(Event.Added)"
    val calls = List("private def check: Rule[Nothing] = bump", "def check(at: Id): Query[Nothing, Unit] = query(at)(bump)")
    for (call <- calls) {
      val updating = aggregate("amount", members = s"$bump\n  $call")
      assertErrors(updating, Error(lineOf(updating, "def check"), updateError))
      val emitting = aggregate("amount", members = s"$added\n  $call", parent = "EventSourced")
      assertErrors(emitting, Error(lineOf(emitting, "def check"), emitError))
      val stopping = machine(members = s"private def bump: Decide[Nothing, Unit] = schedule(1.day)(Stop)\n  $call")
      assertErrors(stopping, Error(lineOf(stopping, "def check"), emitError))
    }
  }
}
