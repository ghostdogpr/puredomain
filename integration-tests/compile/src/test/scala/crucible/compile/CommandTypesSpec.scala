package crucible.compile

import Snippets.{aggregate, exactly, lineOf, Error}

class CommandTypesSpec extends CompileSuite {

  test("a command can't be refused with a rejection it doesn't declare") {
    assertFails(
      aggregate("fail(TooLarge(100))", members = "case class TooLarge(max: Int)"),
      "No given instance of type purelogic.Abort[snippet.Counter.TooLarge]"
    )
  }

  test("a command can't reply with a value of the wrong type, which a method with a concrete reply type names") {
    assertFails(aggregate("\"two\""), "Found:    (\"two\" : String)\nRequired: A")
    val method =
      "case class Receipt(value: Int)\n  private def add(amount: Int): Decide[Closed, Receipt] = { set(State(state.value + amount)); state.value }"
    assertFails(aggregate("add(amount).value", members = method), "Required: snippet.Counter.Receipt")
  }

  test("a request has the rejections and the reply of its command") {
    assertCompiles(aggregate() + exactly("Counter(\"a\", Counter.Command.Add(1))", "crucible.Request[Counter.type, Counter.Closed, Int]"))
    assertFails(
      aggregate() + "\nobject Requests {\n  val add: crucible.Request[Counter.type, Nothing, Int] = Counter(\"a\", Counter.Command.Add(1))\n}\n",
      "Found:    snippet.Counter.Command.Add\nRequired: snippet.Counter.Command[Nothing, Int]"
    )
  }

  test("a request is built from the aggregate's id and one of its own commands, failing where it is built") {
    val other = "enum Other[+E, +A] { case Go extends Other[Nothing, Unit] }"
    val code  = aggregate(members =
      other
    ) + "\nobject Requests {\n  val wrongId = Counter(1, Counter.Command.Add(1))\n  val foreign = Counter(\"a\", Counter.Other.Go)\n}\n"
    assertErrors(
      code,
      Error(lineOf(code, "wrongId"), "Found:    (1 : Int)\nRequired: snippet.Counter.Id"),
      Error(
        lineOf(code, "foreign"),
        "Found:    (snippet.Counter.Other.Go : snippet.Counter.Other[Nothing, Unit])\nRequired: snippet.Counter.Command[Any, Any]"
      )
    )
  }
}
