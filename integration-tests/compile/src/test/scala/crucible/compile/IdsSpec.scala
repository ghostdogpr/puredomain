package crucible.compile

import Snippets.aggregate

class IdsSpec extends CompileSuite {

  test("the id can't be read outside commands, queries, transitions and rules") {
    assertFails(
      aggregate("amount", members = "def name: String = id"),
      "id and context can only be read inside a command, a query, a transition, a rule (a method returning Rule, Read or Decide), onCommand or onEvent."
    )
  }

  test("the id is of the type the aggregate declares") {
    assertFails(aggregate("val number: Int = id; number"), "Found:    snippet.Counter.Id\nRequired: Int")
  }
}
