package crucible.internal

import scala.quoted.*

import crucible.{Decider, Model, Policy, Subscriber}

/**
  * The members of a model, as runtimes and macros find and name them.
  */
private[crucible] object Members {

  def name(member: Decider | Subscriber): String = name(member.getClass)
  // A class that is declared in a method has a number after its name, and the space or the dash of a name has a code.
  def name(named: Class[?]): String              =
    named.getName.replace("$u0020", " ").replace("$minus", "-").split("[.$]").filterNot(_.forall(_.isDigit)).lastOption.getOrElse("?")

  /**
    * `name` after its article, as in "an Order" and "a User".
    */
  def article(name: String): String = s"${if (name.headOption.exists(c => "AEIO".contains(c.toUpper))) "an" else "a"} $name"

  /**
    * The policies of `model`, each with its name in `nameOf` and the first of `capabilities` that implements each capability that it
    * needs, or what keeps a runtime from running `model` with them, one message each.
    */
  def bind(model: Model[?, ?, ?], capabilities: Seq[Any])(nameOf: Policy[?] => String): Either[List[String], List[Policy.Bound[?]]] = {
    def bindPolicy[Caps](policy: Policy[Caps]): Either[List[String], Policy.Bound[Caps]] =
      policy.needs
        .provide(capabilities)
        .left
        .map(_.map(missing => s"${name(policy)} needs ${article(name(missing))}. Give the runtime one."))
        .map(new Policy.Bound(policy, nameOf(policy), _))

    val policies         = model.subscribers.collect { case policy: Policy[?] => policy }
    val unlisted         = for {
      subscriber <- model.subscribers
      from       <- subscriber.on.all
      if !model.aggregates.exists(_ eq from.aggregate)
    } yield s"${name(subscriber)} reads events from ${name(from.aggregate)}. Add ${name(from.aggregate)} to this model."
    val (missing, bound) = policies.partitionMap(bindPolicy(_))
    val invalid          = policies.flatMap { policy =>
      val retries = policy.retries
      val reasons = List(
        Option.when(retries.attempts < 1)(s"attempts is ${retries.attempts}, and must be at least 1"),
        Option.when(retries.first.millis < 0)("first is negative"),
        Option.when(retries.max.millis < retries.first.millis)("max is shorter than first")
      ).flatten
      Option.when(reasons.nonEmpty)(s"${name(policy)}'s retries are invalid: ${reasons.mkString(", ")}.")
    }
    val problems         = (unlisted ++ missing.flatten ++ invalid).distinct
    if (problems.nonEmpty) Left(problems) else Right(bound)
  }

  /**
    * The types that the union `t` joins, which are none for `Nothing`.
    */
  def union(using q: Quotes)(t: q.reflect.TypeRepr): List[q.reflect.TypeRepr] = {
    import q.reflect.*
    t.dealias match {
      case OrType(a, b)                    => union(a) ++ union(b)
      case d if d =:= TypeRepr.of[Nothing] => Nil
      case d                               => List(d)
    }
  }

  /**
    * The types in the tuple `t`.
    */
  def elements(using q: Quotes)(t: q.reflect.TypeRepr): List[q.reflect.TypeRepr] = t.dealias match {
    case q.reflect.AppliedType(_, List(one, rest)) => one :: elements(rest)
    case _                                         => Nil
  }

  /**
    * The objects in `members`, the type of a model's aggregates or of its views and policies. `unknown` fails with a type
    * that isn't an object, such as an abstract one, since a macro would otherwise do nothing for it.
    */
  def objects(using q: Quotes)(members: q.reflect.TypeRepr)(unknown: String => Nothing): List[q.reflect.Symbol] = {
    import q.reflect.*
    def in(t: TypeRepr): List[Symbol] = union(t).flatMap {
      case AndType(a, b)                                                                      => in(a) ++ in(b)
      // An object that a model lists comes as its module class.
      case one if one.typeSymbol.flags.is(Flags.Module)                                       => List(one.typeSymbol.companionModule)
      // The bound Model.Member[C] that a model adds to the union, and not a value of that type.
      case bound if bound.typeSymbol == TypeRepr.of[Decider].typeSymbol && !bound.isSingleton => Nil
      case other                                                                              => unknown(other.show(using Printer.TypeReprShortCode))
    }
    in(members)
  }
}
