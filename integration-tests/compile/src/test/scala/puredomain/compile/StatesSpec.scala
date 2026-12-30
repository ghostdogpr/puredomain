package puredomain.compile

import Snippets.{aggregate, lineOf, Error}

class StatesSpec extends CompileSuite {

  test("the state can't be read outside commands, queries, transitions and rules") {
    val code    = aggregate(members = "def count: Int = state.value")
    val message =
      "state can only be read inside a command, a query, a transition or a rule (a method returning Rule, Read or Decide)."
    assertErrors(code, Error(lineOf(code, "def count"), message))
  }
}
