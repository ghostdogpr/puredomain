package crucible.internal

import scala.quoted.*

/**
  * Splits the transitions given to `states` into the capabilities and the state that they receive, and the outer cases, and fails
  * with a compile error when they have another shape. Both [[MachineReader]] and [[MachineCodegen]] use it.
  */
private[crucible] object TransitionTrees {

  type Capabilities[Symbol] = (reader: Symbol, abort: Symbol, call: Symbol, writer: Symbol, deadlines: Symbol)

  // The case of a state, with the command that its body receives, the type of the next state and the cases of this command.
  type Outer[CaseDef, Symbol, TypeTree] = (state: CaseDef, command: Symbol, next: TypeTree, commands: List[CaseDef])

  def transitions(using q: Quotes)(
    cases: q.reflect.Term
  ): (
    capabilities: Capabilities[q.reflect.Symbol],
    state: q.reflect.Symbol,
    cases: List[Outer[q.reflect.CaseDef, q.reflect.Symbol, q.reflect.TypeTree]]
  ) = {
    import q.reflect.*
    val shape                                                                                               =
      "Write the transitions as a case for each state, whose body is a case for each command: { case Draft(items) => { case Place => Placed(items) } }"
    def notCases(t: Term): Nothing                                                                          = report.errorAndAbort(
      t match {
        case _: Inlined =>
          "The commands of a state can't come from an inline method called with arguments. Share them with an outer case that names the states, such as case Draft(_) | Placed(_, _), or call a helper from a case in each state."
        case _: Match   =>
          "Write the commands of a state as a case block, such as { case Pay(amount) => ... }. A match on another value can't choose them, but a transition can match on it."
        case _          =>
          "Write the commands of a state as a case block, such as { case Pay(amount) => ... }. A state shares the transitions of others through an outer case that names them all, such as case Draft(_) | Placed(_, _)."
      },
      t.pos
    )
    // The cases that a function of one parameter matches its argument with, and what it gives.
    def casesOf(f: Term)(invalid: Term => Nothing): (input: Symbol, result: TypeTree, cases: List[CaseDef]) = f match {
      case Block(List(DefDef(_, List(TermParamClause(List(input))), result, Some(body))), Closure(_, _)) =>
        peel(body) match {
          case Match(on, cases) if peel(on).symbol == input.symbol => (input.symbol, result, cases)
          case other                                               => invalid(other)
        }
      case other                                                                                         => invalid(other)
    }
    def commandsOf(state: CaseDef): Outer[CaseDef, Symbol, TypeTree]                                        = {
      val (command, next, commands) = casesOf(peel(state.rhs))(notCases)
      (state, command, next, commands)
    }
    peel(cases) match {
      case Block(List(DefDef(_, List(TermParamClause(List(reader, abort, call, writer, deadlines))), _, Some(rhs))), Closure(_, _)) =>
        val f                  = peel(rhs)
        val (state, _, outers) = casesOf(f)(_ => report.errorAndAbort(shape, f.pos))
        val capabilities       = (reader = reader.symbol, abort = abort.symbol, call = call.symbol, writer = writer.symbol, deadlines = deadlines.symbol)
        (capabilities, state, outers.map(commandsOf))
      case other                                                                                                                    => report.errorAndAbort(shape, other.pos)
    }
  }

  // A call of an inline method with arguments is kept, since what it is depends on them.
  def peel(using q: Quotes)(t: q.reflect.Term): q.reflect.Term = {
    import q.reflect.*
    t match {
      case Inlined(None | Some(Ident(_) | Select(_, _) | TypeApply(_, _) | Apply(_, Nil)), Nil, e) => peel(e)
      case Typed(e, _)                                                                             => peel(e)
      case Block(Nil, e)                                                                           => peel(e)
      case _                                                                                       => t
    }
  }
}
