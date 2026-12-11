package crucible.compile

import Snippets.{aggregate, lineOf, Error}

class ContextsSpec extends CompileSuite {

  private val customers = "type Context = Customer"

  test("the context can't be read outside handle and read") {
    assertFails(
      aggregate(members = "type Context = Customer\n  def caller: String = context.id", modelMembers = customers),
      "No given instance of type crucible.Call[snippet.Counter.Context, snippet.Counter.Id]"
    )
  }

  test("a model lists an aggregate that reads contexts of a supertype of the model's") {
    assertCompiles(aggregate(members = "type Context = Person", modelMembers = customers))
  }

  test("a model without a context lists an aggregate that reads contexts of type Unit") {
    assertCompiles(aggregate(members = "type Context = Unit"))
  }

  test("a model can't list an aggregate that reads contexts of another type, failing at the model declaration") {
    val other = aggregate(members = "type Context = Customer", modelMembers = "type Context = Person")
    val error = "Counter reads contexts of type Customer, but the model's context is of type Person, which isn't one."
    assertErrors(other, Error(lineOf(other, "List(Counter)"), error))
    val none  = aggregate(members = "type Context = Customer")
    assertErrors(none, Error(lineOf(none, "List(Counter)"), "Counter reads contexts of type Customer, but the model doesn't declare its Context."))
  }

  test("an aggregate declares the type of its contexts as an alias") {
    assertFails(aggregate(members = "type Context <: Customer", modelMembers = customers), "Counter declares Context as an abstract type")
  }

  test("a model lists aggregates that are objects, whose context the compiler knows") {
    val code = aggregate(modelMembers = "val counter: Aggregate = Counter").replace("List(Counter)", "List(counter)")
    assertErrors(code, Error(lineOf(code, "List(counter)"), "snippet.Counters.counter.type is not an object, so a model can't list it."))
  }
}
