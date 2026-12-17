package crucible.internal

import scala.quoted.*
import scala.reflect.ClassTag

import crucible.{Decider, Model, Policy, Subscriber}

/**
  * The members of a model, as runtimes and macros find and name them.
  */
private[crucible] object Members {

  def name(member: Decider | Subscriber): String = name(member.getClass)
  def name(named: Class[?]): String              = named.getName.stripSuffix("$").split("[.$]").lastOption.getOrElse("?")

  /**
    * `name` after its article, as in "an Order".
    */
  def article(name: String): String = s"${if (name.headOption.exists(c => "AEIOU".contains(c.toUpper))) "an" else "a"} $name"

  /**
    * The capability of `capabilities` that extends the trait of `tag`.
    */
  def find[A](capabilities: Seq[Any], tag: ClassTag[A]): Option[A] = capabilities.collectFirst { case tag(found) => found }

  /**
    * What keeps a runtime from running `model` with `capabilities`, one message each.
    */
  def problems(model: Model[?, ?, ?], capabilities: Seq[Any]): List[String] = {
    val policies = model.subscribers.collect { case policy: Policy[?] => policy }
    val unlisted = for {
      subscriber <- model.subscribers
      from       <- subscriber.on.all
      if !model.aggregates.exists(_ eq from.aggregate)
    } yield s"${name(subscriber)} reads events from ${name(from.aggregate)}. Add ${name(from.aggregate)} to this model."
    val missing  = for {
      policy <- policies
      tag    <- policy.needs.tags
      if find(capabilities, tag).isEmpty
    } yield s"${name(policy)} needs ${article(name(tag.runtimeClass))}. Give the runtime one."
    val invalid  = policies.flatMap { policy =>
      val retries = policy.retries
      val reasons = List(
        Option.when(retries.attempts < 1)(s"attempts is ${retries.attempts}, and must be at least 1"),
        Option.when(retries.first.millis < 0)("first is negative"),
        Option.when(retries.max.millis < retries.first.millis)("max is shorter than first")
      ).flatten
      Option.when(reasons.nonEmpty)(s"${name(policy)}'s retries are invalid: ${reasons.mkString(", ")}.")
    }
    (unlisted ++ missing ++ invalid).distinct
  }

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
