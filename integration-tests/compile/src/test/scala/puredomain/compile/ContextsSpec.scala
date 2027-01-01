package puredomain.compile

import Snippets.{aggregate, lineOf, Error}

class ContextsSpec extends CompileSuite {

  test("the context, the id and the time can't be read outside commands, queries, transitions and rules") {
    val members = List("context", "id", "now")
    val code    = aggregate(members = members.map(member => s"def peek${member.capitalize}: String = $member.toString").mkString("\n  "))
    assertErrors(
      code,
      members.map { member =>
        Error(
          lineOf(code, s"$member.toString"),
          "id, context and now can only be read inside a command, a query, a transition, a rule (a method returning Rule, Read or Decide), onCommand, onEvent or a state machine's onTransition."
        )
      }*
    )
  }
}
