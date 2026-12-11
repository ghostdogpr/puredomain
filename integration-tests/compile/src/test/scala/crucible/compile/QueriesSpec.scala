package crucible.compile

import Snippets.{aggregate, query}

class QueriesSpec extends CompileSuite {

  test("a query that reads the state compiles") {
    assertCompiles(aggregate(queries = query("get.value")))
  }

  test("a query can't update the state") {
    assertFails(
      aggregate(queries = query("update(_.copy(value = 1)); 1")),
      "No given instance of type purelogic.State[S] was found for parameter s of method update"
    )
  }

  test("a query can't reply with a value of the wrong type") {
    assertFails(aggregate(queries = query("\"two\"")), "Found:    (\"two\" : String)\nRequired: A")
  }

  test("an aggregate with queries defines read, which can only read the state") {
    assertFails(
      aggregate(queries = query("get.value").replace("def read[", "def answer[")),
      "object creation impossible, since def read[E, A](query: snippet.Counter.Query[E, A]): snippet.Counter.Read[E, A] in trait Queries in package crucible is not defined"
    )
    assertFails(aggregate(queries = query("get.value", result = "Decide[E, A]")), "error overriding method read in trait Queries")
  }
}
