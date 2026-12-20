package crucible.compile

import Snippets.aggregate

class IdsSpec extends CompileSuite {

  test("the id is of the type the aggregate declares") {
    assertFails(aggregate("val number: Int = id; number"), "Found:    snippet.Counter.Id\nRequired: Int")
  }
}
