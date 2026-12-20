package crucible.compile

import Snippets.{aggregate, lineOf, machine, query, Error}

class QueriesSpec extends CompileSuite {

  test("a query that reads the state compiles") {
    assertCompiles(aggregate(members = query("state.value")))
  }

  test("a query can't update the state") {
    assertFails(
      aggregate(members = query("update(_.add(1)); 1")),
      "No given instance of type purelogic.State[S] was found for parameter s of method update"
    )
  }

  test("a state machine's query reads its state, and can't update it") {
    def position(answer: String) = machine(members = query(answer, error = "Nothing"))
    assertCompiles(position("state match { case Playing(at) => at; case _ => 0 }"))
    assertFails(
      position("set(Idle); 0"),
      "Not found: set"
    )
  }

  test("a query can't reply with a value of the wrong type, which its method names") {
    val code = aggregate(members = query("\"two\""))
    assertErrors(code, Error(lineOf(code, "\"two\""), "Found:    (\"two\" : String)\nRequired: Int"))
  }

  test("only the aggregate builds its queries, so a caller can't read the state with a body of its own") {
    val code = aggregate() + "\nobject Reader {\n  val peek = Counter.query(\"a\")(Counter.state.value)\n}\n"
    assertFails(code, "method query in trait Decider cannot be accessed as a member of snippet.Counter.type from object Reader.")
  }

  test("only the aggregate reads its state, its context, its id and the time") {
    List("state", "context", "id", "now").foreach { member =>
      val code = aggregate() + s"\nobject Reader {\n  def peek = Counter.$member\n}\n"
      assertFails(code, s"method $member in trait Decider cannot be accessed as a member of snippet.Counter.type from object Reader.")
    }
  }

  test("a query keeps nothing from where it is built, since it is answered later") {
    val code = aggregate(members = "def peek(using r: purelogic.StateReader[State]): Query[Nothing, Int] = query(\"a\")(state(using r).value)")
    assertFails(code, "cannot flow into capture set {}")
  }
}
