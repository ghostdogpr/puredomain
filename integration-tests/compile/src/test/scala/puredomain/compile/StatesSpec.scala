package puredomain.compile

import Snippets.{aggregate, lineOf, Error}

class StatesSpec extends CompileSuite {

  test("the state can't be read outside commands, queries, transitions and rules") {
    val code = aggregate(members = "def count: Int = state.value")
    assertErrors(code, Error(lineOf(code, "def count"), readError))
  }
}
