package crucible.compile

import Snippets.{aggregate, lineOf, machine, query, Error}

class QueriesSpec extends CompileSuite {

  test("a query that reads the state compiles") {
    assertCompiles(aggregate(members = query("get.value")))
  }

  test("a query can't update the state") {
    assertFails(
      aggregate(members = query("update(_.copy(value = 1)); 1")),
      "No given instance of type purelogic.State[S] was found for parameter s of method update"
    )
  }

  test("a state machine's query reads its state, and can't update it") {
    def position(answer: String) = machine(members = query(answer, error = "Nothing"))
    assertCompiles(position("get match { case Playing(at) => at; case _ => 0 }"))
    assertFails(
      position("set(Idle); 0"),
      "No given instance of type purelogic.StateWriter[snippet.Player.State] was found for parameter s of method set"
    )
  }

  test("a query can't reply with a value of the wrong type, which its method names") {
    val code = aggregate(members = query("\"two\""))
    assertErrors(code, Error(lineOf(code, "\"two\""), "Found:    (\"two\" : String)\nRequired: Int"))
  }

  test("only the aggregate builds its queries, so a caller can't read the state with a body of its own") {
    val code = aggregate() + "\nobject Reader {\n  val peek = Counter.query(\"a\")(get.value)\n}\n"
    assertFails(code, "method query in trait Decider cannot be accessed as a member of snippet.Counter.type from object Reader.")
  }

  test("a query keeps nothing from where it is built, since it is answered later") {
    val code = aggregate(members = "def peek(at: Id)(using state: StateReader[State]): Query[Nothing, Int] = query(at) { state.get.value }")
    assertFails(code, "cannot flow into capture set {}")
  }
}
