package crucible.internal

import scala.quoted.*

import crucible.{Decider, Model, Subscriber}

/**
  * The members of a model, as runtimes and macros find and name them.
  */
private[crucible] object Members {

  def name(member: Decider | Subscriber): String = name(member.getClass)
  def name(named: Class[?]): String              = named.getName.stripSuffix("$").split("[.$]").lastOption.getOrElse("?")

  /**
    * A message for each view or policy that handles the events of an aggregate that `model` doesn't list, since no command
    * could reach that aggregate.
    */
  def unlistedSources(model: Model[?, ?, ?]): List[String] = (for {
    subscriber <- model.subscribers
    from       <- subscriber.on.all
    if !model.aggregates.exists(_ eq from.aggregate)
  } yield s"${name(subscriber)} reads events from ${name(from.aggregate)}. Add ${name(from.aggregate)} to this model.").distinct

  /**
    * The objects in `union`, the type of a model's aggregates or of its views and policies. `unknown` fails with a type
    * that isn't an object, such as an abstract one, since a macro would otherwise do nothing for it.
    */
  def objects(using q: Quotes)(union: q.reflect.TypeRepr)(unknown: String => Nothing): List[q.reflect.Symbol] = {
    import q.reflect.*
    def in(t: TypeRepr): List[Symbol] = t.dealias match {
      case AnnotatedType(a, _)                                          => in(a)
      case AndType(a, b)                                                => in(a) ++ in(b)
      case OrType(a, b)                                                 => in(a) ++ in(b)
      // An object that a model lists comes as its module class.
      case one if one.typeSymbol.flags.is(Flags.Module)                 => List(one.typeSymbol.companionModule)
      // The bound Model.Member[C] that a model adds to the union.
      case bound if bound.typeSymbol == TypeRepr.of[Decider].typeSymbol => Nil
      // A model without views or policies.
      case none if none =:= TypeRepr.of[Nothing]                        => Nil
      case other                                                        => unknown(other.show(using Printer.TypeReprShortCode))
    }
    in(union)
  }
}
