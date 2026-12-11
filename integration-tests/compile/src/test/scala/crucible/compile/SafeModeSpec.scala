package crucible.compile

import Snippets.{aggregate, lineOf, Error}

class SafeModeSpec extends CompileSuite {

  private val refused = "from safe code since it is"

  test("an aggregate that decides purely compiles") {
    assertCompiles(aggregate())
  }

  test("an aggregate can't print") {
    val code = aggregate("println(amount); amount")
    assertErrors(code, Error(lineOf(code, "println"), s"Cannot refer to method println in object Predef $refused tagged @rejectSafe"))
  }

  test("an aggregate can't keep mutable state") {
    val code = aggregate("scala.collection.mutable.ListBuffer(amount).size")
    assertErrors(
      code,
      Error(
        lineOf(code, "ListBuffer"),
        s"Cannot refer to object ListBuffer in package scala.collection.mutable $refused neither compiled in safe mode nor tagged with @assumedSafe"
      )
    )
  }

  test("main code is capture checked, since safe mode turns capture checking on") {
    assertFails(aggregate(members = "def leak(f: () => Unit): () -> Unit = f"), "capability `any` cannot flow into capture set {}")
  }
}
