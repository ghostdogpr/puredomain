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
    assertFails(
      aggregate("amount", members = "private def bump: Rule[Nothing] = update(_.add(1))"),
      "This code needs a State[S]."
    )
  }
}
