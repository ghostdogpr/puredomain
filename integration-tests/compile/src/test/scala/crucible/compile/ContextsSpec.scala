package crucible.compile

import Snippets.aggregate

class ContextsSpec extends CompileSuite {

  test("the context can't be read outside commands, queries, transitions and rules") {
    assertFails(
      aggregate(members = "def caller: String = context.id", context = "Customer"),
      "id and context can only be read inside a command, a query, a transition, a rule (a method returning Rule, Read or Decide), onCommand or onEvent."
    )
  }
}
