package crucible.compile

import Snippets.aggregate

class ContextsSpec extends CompileSuite {

  test("the context, the id and the time can't be read outside commands, queries, transitions and rules") {
    List("context", "id", "now").foreach { member =>
      assertFails(
        aggregate(members = s"def peek: String = $member.toString"),
        "id, context and now can only be read inside a command, a query, a transition, a rule (a method returning Rule, Read or Decide), onCommand or onEvent."
      )
    }
  }
}
