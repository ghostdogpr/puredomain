package puredomain.compile

import Snippets.aggregate

class InvariantsSpec extends CompileSuite {

  private val rules =
    """enum Event { case Added(by: String) }
      |  override val invariants = List(
      |    onState("the value is never negative")(_.value >= 0),
      |    onCommand("adding adds the amount") { case Command.Add(amount) => after.value == before.value + amount },
      |    onEvent("a counter adds for itself, once") { case Event.Added(by) => by == id && before.value <= after.value && events.size == 1 }
      |  )""".stripMargin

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
    assertErrors(
      code,
      Snippets.Error(
        Snippets.lineOf(code, "onState("),
        "before, after and events can only be read inside onCommand, onEvent or a state machine's onTransition."
      )
    )
  }
}
