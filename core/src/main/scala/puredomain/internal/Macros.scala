package puredomain.internal

import scala.quoted.*

import puredomain.*

// This object is public because a package-private macro implementation makes the compiler warn "mocking up superclass".
object Macros {

  def states[S: Type, C: Type, E: Type, Ev: Type, Ctx: Type, Id: Type](
    initial: Expr[S],
    cases: Expr[Transitions[S, C, E, Ev, Ctx, Id]]
  )(using Quotes): Expr[Machine[S, C, E, Ev, Ctx, Id]] = new MachineReader.Reader[S, C, E]().states(initial, cases)

  def lists[G: Type, D: Type](using Quotes): Expr[Model.Lists[G, D]] = {
    import quotes.reflect.*
    if (Expr.summon[D <:< G].isEmpty) {
      val member = TypeRepr.of[D]
      val name   = if (member.termSymbol.exists) member.termSymbol.name else member.show(using Printer.TypeReprShortCode)
      report.errorAndAbort(s"$name isn't listed by the model of this runtime. Add it to the model.")
    }
    '{ new Model.Lists[G, D]() }
  }

  def reads[C: Type, X: Type](using Quotes): Expr[Model.Reads[C, X]] = {
    import quotes.reflect.*
    def isNone(t: TypeRepr): Boolean = t =:= TypeRepr.of[Unit]
    def name(t: TypeRepr): String    = Members.article(t.dealias.widen.show(using Printer.TypeReprShortCode))
    Expr.summon[X <:< C] match {
      case Some(context) => '{ new Model.Reads[C, X]($context) }
      case None          =>
        val (read, sent) = (TypeRepr.of[C], TypeRepr.of[X])
        report.errorAndAbort(
          if (isNone(read)) "The aggregate or state machine reads no context, so send this without one."
          else if (isNone(sent)) s"The aggregate or state machine reads ${name(read)} as its context, so send this with one."
          else s"The aggregate or state machine reads ${name(read)} as its context, and this is ${name(sent)}."
        )
    }
  }

  def capability[T: Type](using Quotes): Expr[T] = {
    import quotes.reflect.*
    TypeRepr.of[T].dealias match {
      case applied: AppliedType =>
        report.errorAndAbort(
          s"The capability ${applied.show(using Printer.TypeReprShortCode)} has type arguments, but a runtime finds a capability by its class alone. Declare its trait without type parameters."
        )
      case _                    => ()
    }
    // One capability can extend another, so one whose type is exactly T comes first. A header such as Policy[Payments &
    // Mail] gives none, since a runtime would only find an implementation of one of the two.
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
