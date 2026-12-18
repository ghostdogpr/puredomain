package crucible.compile

import Snippets.{aggregate, machine, query}

class RulesSpec extends CompileSuite {

  private val rules =
    """case class Full()
      |  private def mustHaveRoom: Rule[Full] = ensure(state.value < 100, Full())
      |  private def mustBeOpen: Rule[Closed] = ensure(context.toString.nonEmpty && id.nonEmpty, Closed())""".stripMargin

  test("a rule is called from a command and a query") {
    assertCompiles(aggregate("mustBeOpen; amount", members = s"$rules\n  ${query("mustBeOpen; state.value")}"))
  }

  test("a rule calls the rules whose rejections are among its own") {
    assertCompiles(
      aggregate("both; amount", members = s"$rules\n  private def both: Rule[Closed | Full] = { mustBeOpen; mustHaveRoom }")
        .replace("Command[Closed, Int]", "Command[Closed | Full, Int]")
    )
    assertFails(
      aggregate("amount", members = s"$rules\n  private def both: Rule[Closed] = { mustBeOpen; mustHaveRoom }"),
      "No given instance of type purelogic.Abort[snippet.Counter.Full]"
    )
    assertFails(aggregate("mustHaveRoom; amount", members = rules), "No given instance of type purelogic.Abort[snippet.Counter.Full]")
  }

  test("a rule that rejects with one case of an error enum names the case's type, since the case is of the enum's type") {
    def jams(ensure: String) = machine(
      transitions = "case Idle => { case Start => jams; Playing(0) }\n    case Playing(at) => { case Stop => Done }",
      members = s"private def jams: Rule[Jammed.type] = $ensure(state != Done && id.nonEmpty, Jammed)"
    )
    assertCompiles(jams("ensure[Jammed.type]"))
    assertFails(jams("ensure"), "No given instance of type purelogic.Abort[snippet.Player.Error]")
  }

  test("a rule can't update the state") {
    assertFails(
      aggregate("amount", members = "private def bump: Rule[Nothing] = update(_.add(1))"),
      "No given instance of type purelogic.State[S] was found for parameter s of method update"
    )
  }
}
