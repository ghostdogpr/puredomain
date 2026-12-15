package crucible.compile

import Snippets.{aggregate, lineOf, Error}

class ContextsSpec extends CompileSuite {

  test("the context can't be read outside commands, queries, transitions and rules") {
    assertFails(
      aggregate(members = "def caller: String = context.id", context = "Customer", model = "Customer"),
      "state, id and context can only be read inside a command, a query, a transition or a rule (a method returning Rule, Read or Decide)."
    )
  }

  test("a model lists an aggregate that reads contexts of a supertype of the model's, such as Any") {
    assertCompiles(aggregate(context = "Person", model = "Customer"))
    assertCompiles(aggregate(model = "Customer"))
    assertCompiles(aggregate(context = "Unit"))
  }

  test("a model can't list an aggregate that reads contexts of another type, failing once at the model") {
    def notMembers(aggregates: String, model: String) = s"Cannot prove that $aggregates <:< crucible.Model.Member[$model]."
    val other                                         = aggregate(context = "Customer", model = "Person")
    assertErrors(other, Error(lineOf(other, "Model[Person](Counter)"), notMembers("snippet.Counter.type", "snippet.Person")))
    val none                                          = aggregate(context = "Customer")
    assertErrors(none, Error(lineOf(none, "Model[Unit](Counter)"), notMembers("snippet.Counter.type", "Unit")))
    val free                                          =
      "object Free extends Aggregate[Int, Any] {\n  case class State()\n  enum Command[+E, +A] { case Noop extends Command[Nothing, Unit] }\n  def initial = State()\n  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match { case Command.Noop => () }\n}\n"
    val among                                         = aggregate(context = "Customer", model = "Person").replace("Model[Person](Counter)", "Model[Person](Free, Counter, Free)") + free
    assertErrors(
      among,
      Error(lineOf(among, "Model[Person](Free, Counter, Free)"), notMembers("snippet.Free.type | snippet.Counter.type", "snippet.Person"))
    )
  }
}
