package puredomain.internal

import scala.quoted.*

import puredomain.{Capability, EventSourced, Model, NotAllowed, Subscriber, View}

private[puredomain] object Members {

  def article(name: String): String = s"${if (name.headOption.exists(c => "AEIO".contains(c.toUpper))) "an" else "a"} $name"

  def problems(model: Model[?, ?], capabilities: Seq[Any]): List[String] = {
    def name(member: Handler | Subscriber): String = Model.nameOf(member.getClass)

    def unlisted(member: Handler | Subscriber, verb: String, handler: Handler): Option[String] =
      Option.unless(model.handlers.exists(_ eq handler))(s"${name(member)} $verb ${name(handler)}. Add ${name(handler)} to this model.")

    val sources  = model.subscribers.flatMap(one => one.on.all.flatMap(from => unlisted(one, "reads events from", from.aggregate)))
    val changed  = model.transactions.flatMap(one => one.header.flatMap(unlisted(one, "changes", _)))
    val missing  = model.policies.flatMap { policy =>
      policy.header.flatMap {
        case handler: Handler          => unlisted(policy, "sends commands to", handler)
        case capability: Capability[?] =>
          Option.when(capability.find(capabilities).isEmpty)(
            s"${name(policy)} needs ${article(Model.nameOf(capability.implementationClass))}. Give the runtime one."
          )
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
    val limits   = model.policies.collect {
      case policy if policy.parallelism < 1 => s"${name(policy)}'s parallelism is ${policy.parallelism}, and must be at least 1."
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
    (sources ++ changed ++ missing ++ invalid ++ limits ++ fills ++ versions ++ counts).distinct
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
    val (owner, name) = rejectionParts(rejection)
    owner.fold(name)(one => s"${one.name.stripSuffix("$")}.$name")
  }

  def rejectionParts(using q: Quotes)(rejection: q.reflect.TypeRepr): (Option[q.reflect.Symbol], String) = {
    import q.reflect.*
    val (part, name) = rejection match {
      case AppliedType(_, List(state, _)) if rejection <:< TypeRepr.of[NotAllowed[?, ?]] => (state, "NotAllowed")
      case _                                                                             => (rejection, rejection.show(using Printer.TypeReprShortCode))
    }
    val owner        = (if (part.termSymbol.exists) part.termSymbol else part.typeSymbol).owner
    (Option.when(owner.flags.is(Flags.Module) && !owner.isPackageDef)(owner), name)
  }

  def elements(using q: Quotes)(t: q.reflect.TypeRepr): List[q.reflect.TypeRepr] = t.dealias match {
    case q.reflect.AppliedType(_, List(one, rest)) => one :: elements(rest)
    case _                                         => Nil
  }

  // `unknown` fails with a type that isn't an object, such as an abstract one, since a macro would otherwise do nothing
  // for it.
  def objects(using q: Quotes)(members: q.reflect.TypeRepr)(unknown: String => Nothing): List[q.reflect.Symbol] = {
    import q.reflect.*
    union(members).map {
      // An object that a model lists comes as its module class.
      case one if one.typeSymbol.flags.is(Flags.Module) => one.typeSymbol.companionModule
      case other                                        => unknown(other.show(using Printer.TypeReprShortCode))
    }
  }
}
