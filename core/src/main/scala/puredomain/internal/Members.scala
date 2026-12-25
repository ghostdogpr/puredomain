package puredomain.internal

import scala.quoted.*

import puredomain.{Capability, Decider, EventSourced, Model, Subscriber, View}

private[puredomain] object Members {

  def article(name: String): String = s"${if (name.headOption.exists(c => "AEIO".contains(c.toUpper))) "an" else "a"} $name"

  // One message for each problem that keeps a runtime from running `model` with these capabilities.
  def problems(model: Model[?, ?], capabilities: Seq[Any]): List[String] = {
    def isListed(aggregate: Decider): Boolean      = model.aggregates.exists(_ eq aggregate)
    def name(member: Decider | Subscriber): String = Model.nameOf(member.getClass)

    val unlisted = for {
      subscriber <- model.subscribers
      from       <- subscriber.on.all
      if !isListed(from.aggregate)
    } yield s"${name(subscriber)} reads events from ${name(from.aggregate)}. Add ${name(from.aggregate)} to this model."
    val missing  = model.policies.flatMap { policy =>
      policy.header.collect {
        case aggregate: Decider if !isListed(aggregate)                         =>
          s"${name(policy)} sends commands to ${name(aggregate)}. Add ${name(aggregate)} to this model."
        case capability: Capability[?] if capability.find(capabilities).isEmpty =>
          s"${name(policy)} needs ${article(Model.nameOf(capability.implementationClass))}. Give the runtime one."
      }
    }
    val invalid  = model.policies.flatMap { policy =>
      val retries = policy.retries
      val reasons = List(
        Option.when(retries.attempts < 1)(s"attempts is ${retries.attempts}, and must be at least 1"),
        Option.when(retries.first.millis < 0)("first is negative"),
        Option.when(retries.max.millis < retries.first.millis)("max is shorter than first")
      ).flatten
      Option.when(reasons.nonEmpty)(s"${name(policy)}'s retries are invalid: ${reasons.mkString(", ")}.")
    }
    val versions = model.subscribers.collect { case view: View[?, ?] if view.version != 1 => view }.flatMap { view =>
      val prefix = s"${name(view)} can't have version ${view.version}:"
      if (view.version < 1) List(s"$prefix the first version is 1.")
      else
        view.on.all.map(_.aggregate).collect {
          case aggregate if !aggregate.isInstanceOf[EventSourced[?, ?]] =>
            s"$prefix it reads ${name(aggregate)}, which keeps no history. Only views of EventSourced aggregates can be rebuilt."
        }
    }
    (unlisted ++ missing ++ invalid ++ versions).distinct
  }

  def union(using q: Quotes)(t: q.reflect.TypeRepr): List[q.reflect.TypeRepr] = {
    import q.reflect.*
    t.dealias match {
      case OrType(a, b)                    => union(a) ++ union(b)
      case d if d =:= TypeRepr.of[Nothing] => Nil
      case d                               => List(d)
    }
  }

  def elements(using q: Quotes)(t: q.reflect.TypeRepr): List[q.reflect.TypeRepr] = t.dealias match {
    case q.reflect.AppliedType(_, List(one, rest)) => one :: elements(rest)
    case _                                         => Nil
  }

  // `unknown` fails with a type that isn't an object, such as an abstract one, since a macro would otherwise do nothing
  // for it.
  def objects(using q: Quotes)(members: q.reflect.TypeRepr)(unknown: String => Nothing): List[q.reflect.Symbol] = {
    import q.reflect.*
    def in(t: TypeRepr): List[Symbol] = union(t).flatMap {
      // An object that a model lists comes as its module class.
      case one if one.typeSymbol.flags.is(Flags.Module) => List(one.typeSymbol.companionModule)
      case other                                        => unknown(other.show(using Printer.TypeReprShortCode))
    }
    in(members)
  }
}
