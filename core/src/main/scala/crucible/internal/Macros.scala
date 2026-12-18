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
    def show(t: TypeRepr): String            = t.show(using Printer.TypeReprShortCode)
    // The context of an abstract type is shown by its upper bound.
    def context(t: TypeRepr): String         = t.memberType(t.typeSymbol.typeMember("Context")) match {
      case TypeBounds(_, upper) => show(upper.dealias)
      case alias                => show(alias.dealias)
    }
    def members(t: TypeRepr): List[TypeRepr] = t.dealias match {
      case OrType(left, right) => members(left) ++ members(right)
      case AnnotatedType(t, _) => members(t)
      case t                   => List(t)
    }
    val wrongs                               = members(TypeRepr.of[G]).filterNot(_ <:< TypeRepr.of[Model.Member[C]]).map { t =>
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
    Expr.summon[D <:< G] match {
      case Some(member) => '{ new Model.Lists[G, D]($member) }
      case None         =>
        val member = TypeRepr.of[D]
        val name   = if (member.termSymbol.exists) member.termSymbol.name else member.show(using Printer.TypeReprShortCode)
        report.errorAndAbort(s"$name isn't listed by the model of this runtime. Add it to the model.")
    }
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
    Expr.summon[T].getOrElse {
      val name = TypeRepr.of[T].typeSymbol.name
      report.errorAndAbort(s"$name can only be used in the cases of a policy that names it in its header, as in Policy[$name].")
    }
  }
}
