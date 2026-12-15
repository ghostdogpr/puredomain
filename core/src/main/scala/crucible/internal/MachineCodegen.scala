package crucible.internal

import scala.quoted.*

import purelogic.{Abort, Reader, StateReader, Writer}

import crucible.*
import crucible.internal.TransitionTrees.transitions

/**
  * Generates a state machine's decision from the user's transitions and its final states. The generated code takes the
  * current state and a command, and returns the next state, or `None` when no case accepts the command. A transition
  * can still reject the command with its own error.
  */
private[crucible] object MachineCodegen {

  // Each outer case becomes a local method that calls the next one, so that each of the user's trees is used once.
  def decide[S: Type, C: Type, E: Type, Ev: Type, Ctx: Type, Id: Type](
    cases: Expr[(StateReader[S], Abort[E], Reader[Call[Ctx, Id]], Writer[Ev]) ?=> PartialFunction[S, PartialFunction[C, S]]],
    finals: List[Type[?]],
    state: Expr[S],
    reader: Expr[StateReader[S]],
    command: Expr[C],
    abort: Expr[Abort[E]],
    call: Expr[Reader[Call[Ctx, Id]]],
    writer: Expr[Writer[Ev]]
  )(using Quotes): Expr[Option[S]] = {
    import quotes.reflect.*
    val (capabilities, vals, outers) = transitions(cases.asTerm)
    val provided                     = Map(
      capabilities.reader -> reader.asTerm,
      capabilities.abort  -> abort.asTerm,
      capabilities.call   -> call.asTerm,
      capabilities.writer -> writer.asTerm
    )
    val owner                        = Symbol.spliceOwner
    val move                         = new TreeMap {
      override def transformTerm(tree: Term)(o: Symbol): Term = tree match {
        case Ident(_) => provided.getOrElse(tree.symbol, tree)
        case _        => super.transformTerm(tree)(o)
      }
    }
    val (tries, first)               = outers.zipWithIndex.foldRight((List.empty[DefDef], '{ None }: Expr[Option[S]])) {
      case ((cd, i), (rest, next)) =>
        val m     = Symbol.newMethod(owner, s"case$$$i", MethodType(Nil)(_ => Nil, _ => TypeRepr.of[Option[S]]))
        val tried = DefDef(
          m,
          _ => {
            val c        = move.transformCaseDef(cd)(m).changeOwner(m)
            val accepted = '{ ${ c.rhs.asExprOf[PartialFunction[C, S]] }.lift($command).orElse($next) }.asTerm.changeOwner(m)
            Some(Match(state.asTerm, List(CaseDef(c.pattern, c.guard, accepted), CaseDef(Wildcard(), None, next.asTerm))))
          }
        )
        (tried :: rest, Apply(Ref(m), Nil).asExprOf[Option[S]])
    }
    val decision                     = finals match {
      case Nil => first.asTerm
      case fs  => Match(state.asTerm, List(CaseDef(Alternatives(fs.map(pattern)), None, '{ None }.asTerm), CaseDef(Wildcard(), None, first.asTerm)))
    }
    Block(vals.map(v => move.transformStatement(v)(owner).changeOwner(owner)) ++ tries, decision).asExprOf[Option[S]]
  }

  // The pattern of a case: its singleton, or a test of its type.
  def pattern(t: Type[?])(using Quotes): quotes.reflect.Tree = {
    import quotes.reflect.*
    TypeRepr.of(using t) match {
      case singleton: TermRef => Ref.term(singleton)
      case tpe                => TypedOrTest(Wildcard(), Inferred(tpe))
    }
  }
}
