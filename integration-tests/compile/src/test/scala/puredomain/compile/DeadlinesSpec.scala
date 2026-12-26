package puredomain.compile

import Snippets.{aggregate, lineOf, machine, query, Error}

class DeadlinesSpec extends CompileSuite {

  private val message = "schedule can only be called inside a command, a transition or a method returning Decide."

  private val again = "schedule(30.minutes)(Command.Add(1))"

  test("a command and a transition schedule their own commands") {
    assertCompiles(aggregate(s"$again; amount"))
    assertCompiles(machine("case Idle => { case Start => schedule(1.hour)(Stop); Playing(0) }\n    case Playing(at) => { case Stop => Done }"))
    assertCompiles(machine("case Idle => { case Start => schedule(now + 1.hour)(Stop); Playing(0) }\n    case Playing(at) => { case Stop => Done }"))
    val foreign = aggregate("schedule(30.minutes)(Event.Added(1)); amount", members = "enum Event { case Added(amount: Int) }")
    assertErrors(
      foreign,
      Error(lineOf(foreign, "schedule("), "Found:    snippet.Counter.Event.Added\nRequired: snippet.Counter.AnyCommand")
    )
  }

  test("a query or a rule can't schedule a command") {
    val answer = aggregate(members = query(s"$again; 1"))
    assertErrors(answer, Error(lineOf(answer, "schedule("), message + writerHint))
    val rule   = aggregate(members = s"private def remind: Rule[Nothing] = $again")
    assertErrors(rule, Error(lineOf(rule, "schedule("), message + writerHint))
  }

  test("a guard can't schedule a command") {
    val code = machine(
      "case Idle if { schedule(1.hour)(Stop); true } => { case Start => Playing(0) }\n    case Playing(at) => { case Stop => Done }"
    )
    assertErrors(code, Error(lineOf(code, "case Idle if"), guardError))
  }
}
