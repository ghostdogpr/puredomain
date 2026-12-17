package crucible.internal

import scala.quoted.*

import crucible.*

/**
  * Implements the macros. `states` takes a state machine's initial state and transitions and returns the code that
  * builds its `Machine`. This object is public because a package-private macro implementation makes the compiler warn
  * "mocking up superclass".
  */
object Macros {

  def states[S: Type, C: Type, E: Type, Ev: Type, Ctx: Type, Id: Type](
    initial: Expr[S],
    cases: Expr[Transitions[S, C, E, Ev, Ctx, Id]]
  )(using Quotes): Expr[Machine[S, C, E, Ev, Ctx, Id]] = new MachineReader.Reader[S, C, E]().states(initial, cases)

  /**
    * The capability `T` that the cases of a policy are given, or an error at the call that uses it.
    */
  def capability[T: Type](using Quotes): Expr[T] = {
    import quotes.reflect.*
    Expr.summon[T].getOrElse {
      val name = TypeRepr.of[T].typeSymbol.name
      report.errorAndAbort(s"$name can only be used in the cases of a policy that names it in its header, as in Policy[$name].")
    }
  }
}
