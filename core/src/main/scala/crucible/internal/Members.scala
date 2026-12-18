package crucible.internal

import scala.quoted.*

import crucible.{Decider, Model, Policy, Subscriber}

/**
  * The members of a model, as runtimes and macros find and name them.
  */
private[crucible] object Members {

  def name(member: Decider | Subscriber): String = name(member.getClass)
  // A class that is declared in a method has a number after its name.
  def name(named: Class[?]): String              = named.getName.split("[.$]").filterNot(_.forall(_.isDigit)).lastOption.getOrElse("?")

  /**
    * `name` after its article, as in "an Order".
    */
  def article(name: String): String = s"${if (name.headOption.exists(c => "AEIOU".contains(c.toUpper))) "an" else "a"} $name"

  /**
    * The policies of `model`, each with the first of `capabilities` that implements each capability that it needs, or what
    * keeps a runtime from running `model` with them, one message each.
    */
  def bind(model: Model[?, ?, ?], capabilities: Seq[Any]): Either[List[String], List[Policy.Bound[?]]] = {
    val policies = model.subscribers.collect { case policy: Policy[?] => policy }
    val unlisted = for {
      subscriber <- model.subscribers
      from       <- subscriber.on.all
      if !model.aggregates.exists(_ eq from.aggregate)
    } yield s"${name(subscriber)} reads events from ${name(from.aggregate)}. Add ${name(from.aggregate)} to this model."
    val bound    = policies.map(bindPolicy(_, capabilities))
    val invalid  = policies.flatMap { policy =>
      val retries = policy.retries
      val reasons = List(
        Option.when(retries.attempts < 1)(s"attempts is ${retries.attempts}, and must be at least 1"),
        Option.when(retries.first.millis < 0)("first is negative"),
        Option.when(retries.max.millis < retries.first.millis)("max is shorter than first")
      ).flatten
      Option.when(reasons.nonEmpty)(s"${name(policy)}'s retries are invalid: ${reasons.mkString(", ")}.")
    }
    val problems = (unlisted ++ bound.flatMap(_.left.getOrElse(Nil)) ++ invalid).distinct
    if (problems.nonEmpty) Left(problems) else Right(bound.flatMap(_.toOption))
  }

  private def bindPolicy[Caps](policy: Policy[Caps], capabilities: Seq[Any]): Either[List[String], Policy.Bound[Caps]] =
    policy.needs
      .provide(capabilities)
      .left
      .map(_.map(missing => s"${name(policy)} needs ${article(name(missing))}. Give the runtime one."))
      .map(new Policy.Bound(policy, _))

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
