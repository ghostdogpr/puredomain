package crucible

import scala.quoted.*

/**
  * Checks at compile time that an aggregate reads the contexts of the model that lists it, and that a model declares
  * no context when a runtime is given commands and queries without one.
  *
  * It is in the package `crucible` itself: a macro implementation that is private to a package enclosing its own makes
  * the compiler warn "mocking up superclass" for its package.
  */
private[crucible] object Contexts {

  /**
    * The aggregate `G` as a model whose context is of type `C` lists it. An aggregate that declares the type of its
    * contexts as an alias reads the model's context if it is one, or `()` if the model doesn't declare it. An aggregate
    * that doesn't declare it reads the model's contexts as values of the abstract type it inherits, which it can't tell
    * anything about, so any context is one.
    */
  def entry[G: Type, C: Type](aggregate: Expr[Aggregate])(using q: Quotes): Expr[Model.Entry[C]] = {
    import q.reflect.*
    val tpe    = TypeRepr.of[G]
    val symbol = tpe.typeSymbol
    if (!symbol.flags.is(Flags.Module)) report.errorAndAbort(s"${Type.show[G]} is not an object, so a model can't list it.")
    val name   = symbol.name.stripSuffix("$")
    val member = symbol.typeMember("Context")
    // The member type as the aggregate sees it.
    val reads  = tpe.select(member)
    if (!member.isAliasType) {
      if (member.owner != TypeRepr.of[Aggregate].typeSymbol)
        report.errorAndAbort(
          s"$name declares Context as an abstract type: declare the type of its contexts as an alias, as in type Context = Customer."
        )
    } else if (undeclared(TypeRepr.of[C])) {
      if (!conforms(TypeRepr.of[Unit], reads))
        report.errorAndAbort(s"$name reads contexts of type ${show(reads)}, but the model doesn't declare its Context.")
    } else if (!conforms(TypeRepr.of[C], reads))
      report.errorAndAbort(
        s"$name reads contexts of type ${show(reads)}, but the model's context is of type ${show(TypeRepr.of[C])}, which isn't one."
      )
    '{ new Model.Entry[C]($aggregate) }
  }

  /**
    * Shows that `C`, the context of a runtime's model, is not declared, or that the model declares a type of which `()`
    * is a value.
    */
  def none[C: Type](using q: Quotes): Expr[Model.NoContext[C]] = {
    import q.reflect.*
    // When the model doesn't declare its context, its aggregates don't read a context of that type, so any value is one.
    if (conforms(TypeRepr.of[Unit], TypeRepr.of[C]) || undeclared(TypeRepr.of[C])) '{ new Model.NoContext[C](().asInstanceOf[C]) }
    else report.errorAndAbort(s"The model's context is of type ${show(TypeRepr.of[C])}, so each command and query is sent with one.")
  }

  // Whether `C` is the context of a model object that doesn't declare it. The context of a model that isn't known to be an
  // object, such as a parameter of type Model, is the abstract type even if the model declares it.
  private def undeclared(using q: Quotes)(t: q.reflect.TypeRepr): Boolean = {
    import q.reflect.*
    t match {
      // Capture checking annotates the types it infers.
      case AnnotatedType(t, _)    => undeclared(t)
      case t @ TypeRef(prefix, _) => t.typeSymbol.owner == TypeRepr.of[Model].typeSymbol && prefix.typeSymbol.flags.is(Flags.Module)
      case _                      => false
    }
  }

  // Whether `from` conforms to `to`, through subtyping or through evidence that the caller has in scope.
  private def conforms(using q: Quotes)(from: q.reflect.TypeRepr, to: q.reflect.TypeRepr): Boolean =
    from.asType match {
      case '[f] => to.asType match { case '[t] => Expr.summon[f <:< t].isDefined }
    }

  // A type as its declaration names it, without the annotations of capture checking.
  private def show(using q: Quotes)(t: q.reflect.TypeRepr): String = {
    import q.reflect.*
    t.dealias match {
      case AnnotatedType(t, _) => show(t)
      case t                   => t.show(using Printer.TypeReprShortCode)
    }
  }
}
