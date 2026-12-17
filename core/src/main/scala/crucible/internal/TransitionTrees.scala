package crucible.internal

import scala.quoted.*

/**
  * Splits the transitions given to `states` into the capabilities they receive, the vals declared before the cases and
  * the outer cases, and fails with a compile error when they have another shape. Both [[MachineReader]] and
  * [[MachineCodegen]] use it.
  */
private[crucible] object TransitionTrees {

  type Capabilities[Symbol] = (reader: Symbol, abort: Symbol, call: Symbol, writer: Symbol, deadlines: Symbol)

  def transitions(using q: Quotes)(
    cases: q.reflect.Term
  ): (Capabilities[q.reflect.Symbol], List[q.reflect.ValDef], List[q.reflect.CaseDef]) = {
    import q.reflect.*
    val shape                                                            =
      "Write the transitions as a case for each state, whose body is a case for each command: { case Draft(items) => { case Place => Placed(items) } }"
    def body(t: Term, vals: List[ValDef]): (List[ValDef], List[CaseDef]) = peel(t) match {
      case Block(List(DefDef(_, _, _, Some(Match(_, cs)))), Closure(_, _))                   => (vals, cs)
      case Block(stats, e) if stats.forall { case ValDef(_, _, _) => true; case _ => false } => body(e, vals ++ stats.collect { case v: ValDef => v })
      case other                                                                             => report.errorAndAbort(shape, other.pos)
    }
    peel(cases) match {
      case Block(List(DefDef(_, List(TermParamClause(List(reader, abort, call, writer, deadlines))), _, Some(rhs))), Closure(_, _)) =>
        val (vals, outers) = body(rhs, Nil)
        ((reader = reader.symbol, abort = abort.symbol, call = call.symbol, writer = writer.symbol, deadlines = deadlines.symbol), vals, outers)
      case other                                                                                                                    => report.errorAndAbort(shape, other.pos)
    }
  }

  // A call of an inline method with arguments is kept, since what it is depends on them.
  def peel(using q: Quotes)(t: q.reflect.Term): q.reflect.Term = {
    import q.reflect.*
    t match {
      case Inlined(None | Some(Ident(_) | Select(_, _) | TypeApply(_, _)), Nil, e) => peel(e)
      case Typed(e, _)                                                             => peel(e)
      case Block(Nil, e)                                                           => peel(e)
      case _                                                                       => t
    }
  }
}
