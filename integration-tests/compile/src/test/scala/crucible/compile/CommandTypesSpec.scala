package crucible.compile

import Snippets.aggregate

class CommandTypesSpec extends CompileSuite {

  test("a command can't be refused with a rejection it doesn't declare") {
    assertFails(
      aggregate("fail(TooLarge(100))", members = "case class TooLarge(max: Int)"),
      "No given instance of type purelogic.Abort[snippet.Counter.TooLarge]"
    )
  }

  test("a command can't reply with a value of the wrong type") {
    assertFails(aggregate("\"two\""), "Found:    (\"two\" : String)\nRequired: A")
  }
}
