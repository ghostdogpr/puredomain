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
    * The model with the context `C` that lists `aggregates`, or an error with a line for each that reads neither `C` nor
    * `Unit`.
    */
  def modelOf[C: Type, G <: Decider: Type](aggregates: Expr[Seq[G]])(using Quotes): Expr[Model[C, G & Model.Member[C], Nothing]] = {
    import quotes.reflect.*
    def show(t: TypeRepr): String    = t.show(using Printer.TypeReprShortCode)
    // The context of an abstract type is shown by its upper bound.
    def context(t: TypeRepr): String = t.memberType(t.typeSymbol.typeMember("Context")) match {
      case TypeBounds(_, upper) => show(upper.dealias)
      case alias                => show(alias.dealias)
    }
    val wrongs                       = Members.union(TypeRepr.of[G]).filterNot(_ <:< TypeRepr.of[Model.Member[C]]).map { t =>
      val name = if (t.termSymbol.exists) t.termSymbol.name else show(t)
      s"$name reads ${Members.article(context(t))}. An aggregate reads the model's context, ${show(TypeRepr.of[C])}, or none, with Unit."
    }
    if (wrongs.nonEmpty) report.errorAndAbort(wrongs.distinct.mkString("\n"))
    '{ Model.fromAggregates[C, G & Model.Member[C]](${ aggregates.asExprOf[Seq[G & Model.Member[C]]] }.toList) }
  }

  /**
    * The evidence that `D` is one of the members `G` of a model, or an error that names `D`.
    */
  def lists[G: Type, D: Type](using Quotes): Expr[Model.Lists[G, D]] = {
    import quotes.reflect.*
    if (Expr.summon[D <:< G].isEmpty) {
      val member = TypeRepr.of[D]
      val name   = if (member.termSymbol.exists) member.termSymbol.name else member.show(using Printer.TypeReprShortCode)
      report.errorAndAbort(s"$name isn't listed by the model of this runtime. Add it to the model.")
    }
    '{ new Model.Lists[G, D]() }
  }

  /**
    * The capability `T` that the cases of a policy are given, or an error at the call that uses it. A runtime finds an
    * implementation by its class, which doesn't tell type arguments apart.
    */
  def capability[T: Type](using Quotes): Expr[T] = {
    import quotes.reflect.*
    TypeRepr.of[T].dealias match {
      case applied: AppliedType =>
        report.errorAndAbort(
          s"The capability ${applied.show(using Printer.TypeReprShortCode)} has type arguments, but a runtime finds a capability by its class alone. Declare its trait without type parameters."
        )
      case _                    => ()
    }
    // The cases are given each capability of the header, and one can extend another, so the one of this type comes first.
    // A runtime finds an implementation of one side only of a header such as Policy[Payments & Mail], so that one gives none.
    def find(ignored: List[Symbol]): Option[Expr[T]] =
      Expr.summonIgnoring[T](ignored*).filterNot(one => ignored.contains(one.asTerm.symbol)).flatMap { one =>
        one.asTerm.tpe.widen.dealias match {
          case t if t =:= TypeRepr.of[T] => Some(one)
          case AndType(_, _)             => find(one.asTerm.symbol :: ignored)
          case _                         => find(one.asTerm.symbol :: ignored).orElse(Some(one))
        }
      }
    find(Nil).getOrElse {
      val name = TypeRepr.of[T].typeSymbol.name
      report.errorAndAbort(s"$name can only be used in the cases of a policy that names it in its header, as in Policy[$name].")
    }
  }
}
