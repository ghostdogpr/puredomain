package crucible.compile

import Snippets.{aggregate, machine}

class InvariantsSpec extends CompileSuite {

  private val rules =
    """enum Event { case Added(by: String) }
      |  override val invariants = List(
      |    onState("the value is never negative")(_.value >= 0),
      |    onCommand("adding adds the amount") { case Command.Add(amount) => after.value == before.value + amount },
      |    onEvent("a counter adds for itself, once") { case Event.Added(by) => by == id && before.value <= after.value && events.size == 1 }
      |  )""".stripMargin

  test("an aggregate and a state machine declare invariants on their states, commands and events") {
    assertCompiles(aggregate(members = rules))
    assertCompiles(
      machine(members = """override val invariants = List(
          |    onState("a position is never negative") { case Playing(at) => at >= 0 },
          |    onCommand("stopping ends") { case Stop => after == Done }
          |  )""".stripMargin)
    )
  }

  test("an invariant that doesn't return a Boolean doesn't compile") {
    val code = aggregate(members = rules.replace("_.value >= 0", "_.value").replace("after.value == before.value + amount", "after.value"))
    assertErrors(
      code,
      Snippets.Error(Snippets.lineOf(code, "onState("), "Found:    (_$1.value : Int)\nRequired: Boolean"),
      Snippets.Error(Snippets.lineOf(code, "onCommand("), "Found:    (snippet.Counter.State#value : Int)\nRequired: Boolean")
    )
  }

  test("an invariant on states can't read the state before or after a command") {
    val code = aggregate(members = rules.replace("_.value >= 0", "_.value >= before.value"))
    assertErrors(code, Snippets.Error(Snippets.lineOf(code, "onState("), "before, after and events can only be read inside onCommand or onEvent."))
  }
}
