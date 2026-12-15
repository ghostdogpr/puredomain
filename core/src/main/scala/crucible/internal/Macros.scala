package crucible.internal

import scala.quoted.*

import purelogic.{Abort, Reader, StateReader, Writer}

import crucible.*

/**
  * Implements the `states` macro: it takes a state machine's initial state and transitions and returns the code that
  * builds its `Machine`. It is public because a package-private macro implementation makes the compiler warn
  * "mocking up superclass".
  */
object Macros {

  def states[S: Type, C: Type, E: Type, Ev: Type, Ctx: Type, Id: Type](
    initial: Expr[S],
    cases: Expr[(StateReader[S], Abort[E], Reader[Call[Ctx, Id]], Writer[Ev]) ?=> PartialFunction[S, PartialFunction[C, S]]]
  )(using Quotes): Expr[Machine[S, C, E, Ev, Ctx, Id]] = new MachineReader.Reader[S, C, E]().states(initial, cases)
}
