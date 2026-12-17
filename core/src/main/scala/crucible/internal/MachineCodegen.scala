package crucible.internal

import scala.quoted.*

import crucible.*
import crucible.internal.TransitionTrees.{transitions, Capabilities}

/**
  * Generates a state machine's decision from the user's transitions and its final states. The generated code takes the
  * current state and a command, and returns the next state, or `None` when no case accepts the command. A transition
  * can still reject the command with its own error.
  */
private[crucible] object MachineCodegen {

  // Each outer case becomes a local method that calls the next one, so that each of the user's trees is used once.
  def decide[S: Type, C: Type, E: Type, Ev: Type, Ctx: Type, Id: Type](
    cases: Expr[Transitions[S, C, E, Ev, Ctx, Id]],
    finals: List[Type[?]],
    state: Expr[S],
    command: Expr[C],
    handlers: Capabilities[Expr[Any]]
  )(using Quotes): Expr[Option[S]] = {
    import quotes.reflect.*
    val (capabilities, vals, outers) = transitions(cases.asTerm)
    val owner                        = Symbol.spliceOwner
    // A shared transition can use the capabilities, so its val is given a type that says so.
    val capturing                    = '{ new scala.annotation.retainsCap() }.asTerm
    val shared                       =
      vals.map(v => (v, Symbol.newVal(owner, v.name, AnnotatedType(v.tpt.tpe.widen, capturing), Flags.EmptyFlags, Symbol.noSymbol)))
    val provided                     =
      (capabilities.toList.zip(handlers.toList.map(_.asTerm)) ++ shared.map((v, moved) => (v.symbol, Ref(moved)))).toMap
    class Move extends TreeMap {
      override def transformTerm(tree: Term)(o: Symbol): Term = tree match {
        case Ident(_) => provided.getOrElse(tree.symbol, tree)
        case _        => super.transformTerm(tree)(o)
      }
    }
    val move = new Move
    // The commands of a state: what their cases contain is only moved.
    val commands       = new Move {
      override def transformTerm(tree: Term)(o: Symbol): Term = tree match {
        // A type written on the commands says that they can't use the capabilities, so it is dropped.
        case Typed(written, tpt) if tpt.tpe <:< TypeRepr.of[PartialFunction[C, S]]                             => transformTerm(written)(o)
        // Each next state is ascribed its type, so that an error about what it captures names that type.
        case Block(List(d @ DefDef(name, params, tpt, Some(m @ Match(command, cs)))), closure @ Closure(_, _)) =>
          val ascribed = cs.map(c => CaseDef.copy(c)(c.pattern, c.guard, Typed(c.rhs, TypeTree.of(using tpt.tpe.asType))))
          move.transformTerm(Block.copy(tree)(List(DefDef.copy(d)(name, params, tpt, Some(Match.copy(m)(command, ascribed)))), closure))(o)
        case _                                                                                                 => super.transformTerm(tree)(o)
      }
    }
    val (tries, first) = outers.zipWithIndex.foldRight((List.empty[DefDef], '{ None }: Expr[Option[S]])) {
      case ((cd, i), (rest, next)) =>
        val m     = Symbol.newMethod(owner, s"case$$$i", MethodType(Nil)(_ => Nil, _ => TypeRepr.of[Option[S]]))
        val tried = DefDef(
          m,
          _ => {
            val moved    = CaseDef.copy(cd)(move.transformTree(cd.pattern)(m), cd.guard.map(move.transformTerm(_)(m)), commands.transformTerm(cd.rhs)(m))
            val c        = moved.changeOwner(m)
            val accepted = '{ ${ c.rhs.asExprOf[PartialFunction[C, S]] }.lift($command).orElse($next) }.asTerm.changeOwner(m)
            Some(Match(state.asTerm, List(CaseDef(c.pattern, c.guard, accepted), CaseDef(Wildcard(), None, next.asTerm))))
          }
        )
        (tried :: rest, Apply(Ref(m), Nil).asExprOf[Option[S]])
    }
    val decision       = finals match {
      case Nil => first.asTerm
      case fs  => Match(state.asTerm, List(CaseDef(Alternatives(fs.map(pattern)), None, '{ None }.asTerm), CaseDef(Wildcard(), None, first.asTerm)))
    }
    val declared       =
      shared.map((v, moved) => ValDef(moved, v.rhs.map(rhs => commands.transformTerm(rhs)(moved).changeOwner(moved))))
    Block(declared ++ tries, decision).asExprOf[Option[S]]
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
