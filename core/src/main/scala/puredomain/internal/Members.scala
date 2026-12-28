package puredomain.internal

import scala.quoted.*

import puredomain.{Capability, EventSourced, Model, NotAllowed, Subscriber, View}

private[puredomain] object Members {

  def article(name: String): String = s"${if (name.headOption.exists(c => "AEIO".contains(c.toUpper))) "an" else "a"} $name"

  // One message for each problem that keeps a runtime from running `model` with these capabilities.
  def problems(model: Model[?, ?], capabilities: Seq[Any]): List[String] = {
    def isListed(handler: Handler): Boolean        = model.handlers.exists(_ eq handler)
    def name(member: Handler | Subscriber): String = Model.nameOf(member.getClass)

    val unlisted = for {
      subscriber <- model.subscribers
      from       <- subscriber.on.all
      if !isListed(from.aggregate)
    } yield s"${name(subscriber)} reads events from ${name(from.aggregate)}. Add ${name(from.aggregate)} to this model."
    val apart    = for {
      transaction <- model.transactions
      aggregate   <- transaction.header
      if !isListed(aggregate)
    } yield s"${name(transaction)} changes ${name(aggregate)}. Add ${name(aggregate)} to this model."
    val missing  = model.policies.flatMap { policy =>
      policy.header.collect {
        case handler: Handler if !isListed(handler)                             =>
          s"${name(policy)} sends commands to ${name(handler)}. Add ${name(handler)} to this model."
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
    val views    = model.subscribers.collect { case view: View[?, ?] => view }
    val fills    = for {
      view <- views
      from <- view.fill.all
      if !view.on.all.exists(_.aggregate eq from.aggregate)
    } yield s"${name(view)} has a fill from ${name(from.aggregate)}, but reads none of its events. Add from(${name(from.aggregate)}) to its on."
    val versions = views.filter(_.version != 1).flatMap { view =>
      val prefix = s"${name(view)} can't have version ${view.version}:"
      if (view.version < 1) List(s"$prefix the first version is 1.")
      else
        view.on.all.map(_.aggregate).collect {
          case aggregate if !aggregate.isInstanceOf[EventSourced[?, ?]] && !view.fill.all.exists(_.aggregate eq aggregate) =>
            s"$prefix it reads ${name(aggregate)}, which keeps no history. Add a fill to ${name(view)} that says what its instances give."
        }
    }
    val counts   = model.aggregates.collect {
      case aggregate: EventSourced[?, ?] if aggregate.snapshotEvery < 1 =>
        s"${name(aggregate)}'s snapshotEvery is ${aggregate.snapshotEvery}, and must be at least 1."
    }
    (unlisted ++ apart ++ missing ++ invalid ++ fills ++ versions ++ counts).distinct
  }

  def union(using q: Quotes)(t: q.reflect.TypeRepr): List[q.reflect.TypeRepr] = {
    import q.reflect.*
    t.dealias match {
      case OrType(a, b)                    => union(a) ++ union(b)
      case d if d =:= TypeRepr.of[Nothing] => Nil
      case d                               => List(d)
    }
  }

  // With the object that declares it, as the user writes it, since many objects can have an `Error`.
  def nameOfRejection(using q: Quotes)(rejection: q.reflect.TypeRepr): String = {
    import q.reflect.*
    def nameIn(t: TypeRepr, name: String): String = {
      val owner = (if (t.termSymbol.exists) t.termSymbol else t.typeSymbol).owner
      if (owner.flags.is(Flags.Module) && !owner.isPackageDef) s"${owner.name.stripSuffix("$")}.$name" else name
    }
    rejection match {
      case AppliedType(_, List(state, _)) if rejection <:< TypeRepr.of[NotAllowed[?, ?]] => nameIn(state, "NotAllowed")
      case _                                                                             => nameIn(rejection, rejection.show(using Printer.TypeReprShortCode))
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
