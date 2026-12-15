package crucible.compile

import Snippets.{aggregate, machine}

class InvariantsSpec extends CompileSuite {

  private val rules =
    """override val invariants = List(
      |    invariant("the value is never negative")(_.value >= 0),
      |    stepInvariant("adding adds the amount") { case Step(before, Command.Add(amount), after, _) => after.value == before.value + amount }
      |  )""".stripMargin

  test("an aggregate and a state machine declare invariants and step invariants in their definition") {
    assertCompiles(aggregate(members = rules))
    assertCompiles(
      machine(members = """override val invariants = List(
          |    invariant("a position is never negative") { case Playing(at) => at >= 0 },
          |    stepInvariant("stopping ends") { case Step(_, Stop, after, _) => after == Done }
          |  )""".stripMargin)
    )
  }

  test("an invariant or a step invariant that doesn't return a Boolean doesn't compile") {
    val code = aggregate(members = rules.replace("_.value >= 0", "_.value").replace("after.value == before.value + amount", "after.value"))
    assertErrors(
      code,
      Snippets.Error(Snippets.lineOf(code, "invariant(\"the value"), "Found:    (_$1.value : Int)\nRequired: Boolean"),
      Snippets.Error(Snippets.lineOf(code, "stepInvariant("), "Found:    (after.value : Int)\nRequired: Boolean")
    )
  }
}
