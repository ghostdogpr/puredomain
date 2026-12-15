package crucible.compile

import Snippets.{aggregate, lineOf, Error}

class StatesSpec extends CompileSuite {

  test("the state can't be read outside commands, queries, transitions and rules") {
    val code     = aggregate(members = "def current: Int = state.value")
    // Scala adds the import suggestion because PureLogic has a given that builds a state reader.
    val message  =
      "state, id and context can only be read inside a command, a query, a transition or a rule (a method returning Rule, Read or Decide)."
    val proposal =
      "\n\nThe following import might make progress towards fixing the problem:\n\n  import purelogic.Rollback.StateInScope.fromState\n\n"
    assertErrors(code, Error(lineOf(code, "def current"), message + proposal))
  }
}
