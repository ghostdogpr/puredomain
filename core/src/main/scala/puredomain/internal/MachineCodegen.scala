package puredomain.internal

import scala.quoted.*

import puredomain.*
import puredomain.internal.TransitionTrees.{transitions, Capabilities}

// Generates the decision of a state machine: a function of the state and the command that returns the next state, or
// None when no case accepts the command.
private[puredomain] object MachineCodegen {

  // Each outer case becomes a local method that calls the next one, so that each of the user's trees is used once.
  def decide[S: Type, C: Type, E: Type, Ev: Type, Ctx: Type, Id: Type](
    cases: Expr[Transitions[S, C, E, Ev, Ctx, Id]],
    finals: List[Type[?]],
    state: Expr[S],
    command: Expr[C],
    handlers: Capabilities[Expr[Any]]
  )(using Quotes): Expr[Option[S]] = {
    import quotes.reflect.*
    val (capabilities, current, outers) = transitions(cases.asTerm)
    val owner                           = Symbol.spliceOwner
    val replacements                    =
      capabilities.toList.zip(handlers.toList.map(_.asTerm)).toMap ++ outers.map(_.command -> command.asTerm) + (current -> state.asTerm)
    val move                            = new TreeMap {
      override def transformTerm(tree: Term)(o: Symbol): Term = tree match {
        case Ident(_)      => replacements.getOrElse(tree.symbol, tree)
        // It only names its method, and a copy would lose the position of its type, which -Xcheck-macros requires.
        case Closure(_, _) => tree
        case _             => super.transformTerm(tree)(o)
      }
      // A TreeMap doesn't go into what a pattern binds, and fails on a named pattern, whose name the compiler needs to
      // look into a named tuple of one field.
      override def transformTree(tree: Tree)(o: Symbol): Tree = tree match {
        case Bind(name, pattern)     => Bind.copy(tree)(name, transformTree(pattern)(o))
        case NamedArg(name, pattern) => transformSubTrees(List(pattern))(o).headOption.fold(tree)(NamedArg.copy(tree)(name, _))
        case _                       => super.transformTree(tree)(o)
      }
    }
    val (tries, first)                  = outers.zipWithIndex.foldRight((List.empty[DefDef], '{ None }: Expr[Option[S]])) {
      case (((outer, _, target, commands), i), (rest, next)) =>
        val m         = Symbol.newMethod(owner, s"case$$$i", MethodType(Nil)(_ => Nil, _ => TypeRepr.of[Option[S]]))
        val otherwise = CaseDef(Wildcard(), None, next.asTerm)
        // Each next state is ascribed its type, so that an error about what it captures names that type.
        val tried     = DefDef(
          m,
          _ => {
            def caseOf(cd: CaseDef)(rhs: Term) =
              CaseDef(move.transformTree(cd.pattern)(m), cd.guard.map(move.transformTerm(_)(m)), rhs).changeOwner(m)
            val accepted                       = commands.map { cd =>
              target.tpe.asType match {
                case '[s] => caseOf(cd)('{ Some[s](${ Typed(move.transformTerm(cd.rhs)(m), TypeTree.of[s]).asExprOf[s] }) }.asTerm)
              }
            }
            Some(Match(state.asTerm, List(caseOf(outer)(Match(command.asTerm, accepted :+ otherwise)), otherwise)))
          }
        )
        (tried :: rest, Apply(Ref(m), Nil).asExprOf[Option[S]])
    }
    val decision                        = finals match {
      case Nil => first.asTerm
      case fs  => Match(state.asTerm, List(CaseDef(Alternatives(fs.map(pattern)), None, '{ None }.asTerm), CaseDef(Wildcard(), None, first.asTerm)))
    }
    Block(tries, decision).asExprOf[Option[S]]
  }

  def pattern(t: Type[?])(using Quotes): quotes.reflect.Tree = {
    import quotes.reflect.*
    TypeRepr.of(using t) match {
      case singleton: TermRef => Ref.term(singleton)
      case tpe                => TypedOrTest(Wildcard(), Inferred(tpe))
    }
  }
}
