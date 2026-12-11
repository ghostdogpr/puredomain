package crucible.compile

import Snippets.aggregate

class IdsSpec extends CompileSuite {

  test("the id can't be read outside handle and read") {
    assertFails(
      aggregate("amount", members = "def name: String = id"),
      "No given instance of type crucible.Call[snippet.Counter.Context, snippet.Counter.Id]"
    )
  }

  test("the id is of the type the aggregate declares") {
    assertFails(aggregate("val number: Int = id; number"), "Found:    snippet.Counter.Id\nRequired: Int")
  }
}
