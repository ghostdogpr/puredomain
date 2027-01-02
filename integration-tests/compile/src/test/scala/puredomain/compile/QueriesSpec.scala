package puredomain.compile

import Snippets.{aggregate, lineOf, query, Error}

class QueriesSpec extends CompileSuite {

  test("a query can't update the state") {
    val code = aggregate(members = query("update(_.add(1)); 1"))
    assertErrors(code, Error(lineOf(code, "update("), updateError))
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
    val members = List("state", "context", "id", "now")
    val code    = aggregate() + members.map(member => s"  def peek${member.capitalize} = Counter.$member").mkString("\nobject Reader {\n", "\n", "\n}\n")
    assertErrors(
      code,
      members.map { member =>
        Error(
          lineOf(code, s"Counter.$member"),
          s"method $member in trait Decider cannot be accessed as a member of snippet.Counter.type from object Reader.\n  protected method $member can only be accessed from trait Decider in package puredomain or one of its subclasses."
        )
      }*
    )
  }

  test("queryAll only reads the state") {
    assertCompiles(aggregate(members = "val all = queryAll(state.value)"))
    for (member <- List("context", "id", "now")) {
      val code = aggregate(members = s"val all = queryAll((state.value, $member))")
      assertErrors(code, Error(lineOf(code, "queryAll"), callError))
    }
    val code = aggregate(members = "val all = queryAll(ensure(state.value > 0, Closed()))")
    assertErrors(code, Error(lineOf(code, "queryAll"), unlisted("Counter.Closed", "the rejections of the command")))
  }

  test("the key of queryAllBy only reads the state") {
    assertCompiles(aggregate(members = "val ofValue = queryAllBy(Some(state.value), version = 2)(state)"))
    for (member <- List("context", "id", "now")) {
      val code = aggregate(members = s"val ofValue = queryAllBy(Some($member))(state)")
      assertErrors(code, Error(lineOf(code, "queryAllBy"), callError))
    }
  }

  test("queryAllBy can only be the value of a public val of an aggregate, since its index has the name of this val") {
    val list = "queryAllBy(Some(state.value))(state)"
    for (
      members <- List(
                   s"def ofValue = $list",
                   s"def ofValue(n: Int) = { val one = $list; one(n) }",
                   s"private val ofValue = $list",
                   s"protected val ofValue = $list",
                   s"object Lists { val ofValue = $list }",
                   s"val ofValue = () => $list"
                 )
    ) {
      val code = aggregate(members = members)
      assertErrors(
        code,
        Error(lineOf(code, "queryAllBy"), "queryAllBy is stored under the name of its val, so declare it as a public val of the aggregate.")
      )
    }
  }

  test("an event-sourced aggregate has no queryAll") {
    val code = aggregate("amount", parent = "EventSourced", members = "def evolve(state: State, event: Event) = state\n  val all = queryAll(state)")
    assertFails(code, "Not found: queryAll")
  }

  test("a query keeps nothing from where it is built, since it is answered later") {
    val code = aggregate(members = "def peek(using r: purelogic.StateReader[State]): Query[Nothing, Int] = query(\"a\")(state(using r).value)")
    assertFails(code, "cannot flow into capture set {}")
  }
}
