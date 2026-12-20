package crucible.compile

import Snippets.{aggregate, lineOf, Error}

class ContextsSpec extends CompileSuite {

  test("the context can't be read outside commands, queries, transitions and rules") {
    assertFails(
      aggregate(members = "def caller: String = context.id", context = "Customer", model = "Customer"),
      "id and context can only be read inside a command, a query, a transition, a rule (a method returning Rule, Read or Decide), onCommand or onEvent."
    )
  }

  test("a model lists the aggregates that read its context, and those that read none, with Unit, whatever its context") {
    assertCompiles(aggregate(context = "Customer", model = "Customer"))
    assertCompiles(aggregate(model = "Customer"))
    assertCompiles(aggregate())
  }

  test("a model can't list an aggregate that reads another context, even a supertype of its own") {
    def wrongContext(context: String, model: String) = s"Counter reads $context. An aggregate reads the model's context, $model, or none, with Unit."
    for (
      (context, model, read) <-
        List(("Customer", "Person", "a Customer"), ("Person", "Customer", "a Person"), ("Any", "Customer", "an Any"), ("User", "Customer", "a User"))
    ) {
      val code = aggregate(context = context, model = model)
      assertErrors(code, Error(lineOf(code, s"Model[$model](Counter)"), wrongContext(read, model)))
    }
    val none                                         = aggregate(context = "Customer")
    assertErrors(none, Error(lineOf(none, "Model[Unit](Counter)"), wrongContext("a Customer", "Unit")))
  }

  test(
    "a model names, in one error, each aggregate that reads another context, listed as arguments or from a sequence, or the bound of an abstract type"
  ) {
    def noop(name: String, context: String) =
      s"object $name extends Aggregate[Int, $context] {\n  case class State()\n  enum Command[+E, +A] { case Noop extends Command[Nothing, Unit] }\n  def initial = State()\n  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match { case Command.Noop => () }\n}\n"
    val wrongs                              =
      "Counter reads a Customer. An aggregate reads the model's context, Person, or none, with Unit.\nOther reads a String. An aggregate reads the model's context, Person, or none, with Unit."
    for (
      listed <- List(
                  "Model[Person](Free, Counter, Free, Other, Counter)",
                  "Model[Person](List[Free.type | Counter.type | Other.type](Free, Counter, Other)*)"
                )
    ) {
      val code =
        aggregate(context = "Customer", model = "Person").replace("Model[Person](Counter)", listed) + noop("Free", "Unit") + noop("Other", "String")
      assertErrors(code, Error(lineOf(code, listed), wrongs))
    }
    val generic                             = aggregate(model = "Person")
      .replace("val Counters = Model[Person](Counter)", "def assemble[G <: Decider & Singleton](listed: List[G]) = Model[Person](listed*)")
    assertErrors(
      generic,
      Error(lineOf(generic, "Model[Person](listed*)"), "G reads an Any. An aggregate reads the model's context, Person, or none, with Unit.")
    )
  }
}
