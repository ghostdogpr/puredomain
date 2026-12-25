package puredomain

import scala.annotation.publicInBinary
import scala.language.experimental.safe

import puredomain.internal.Macros

/**
  * A domain. It lists its aggregates, then its views and policies if it has any:
  * {{{
  * val Shop = Model(Inventory, Order, Delivery)(Sales, Billing)
  * }}}
  * A runtime only reaches what its model lists.
  */
final class Model[G <: Decider, W <: Subscriber] private (
  val aggregates: List[Decider],
  private[puredomain] val subscribers: List[W]
) extends caps.Pure {

  private[puredomain] def policies: List[Policy[?]] = subscribers.collect { case policy: Policy[?] => policy }

  // Here and below, Singleton keeps the union of the types of the objects, which the compiler would otherwise widen.

  /**
    * Adds views and policies to this model.
    */
  def apply[V <: Subscriber & Singleton](subscribers: V*): Model[G, W | V] =
    new Model(aggregates, Model.distinctMembers(this.subscribers ++ subscribers))

  /**
    * The model as a Mermaid flowchart. Its arrows go from an aggregate to the views and the policies that receive its
    * events, and from a policy to what its header names.
    */
  def mermaid: String = {
    val parts                                       = Model.distinctMembers(aggregates ++ subscribers ++ policies.flatMap(_.header))
    def nameOf(part: AnyRef): String                = Model.nameOf(part.getClass)
    val ids                                         = parts.zip(Graph.ids(parts.map(nameOf)))
    def isLinked(from: AnyRef, to: AnyRef): Boolean = (from, to) match {
      case (aggregate: Decider, subscriber: Subscriber) => subscriber.on.all.exists(_.aggregate eq aggregate)
      case (policy: Policy[?], _)                       => policy.header.exists(_ eq to)
      case _                                            => false
    }
    def node(part: AnyRef, id: String): String      = {
      val (kind, open, close) = part match {
        case _: Decider       => ("aggregate", "[", "]")
        case _: Policy[?]     => ("policy", "{{", "}}")
        case _: Capability[?] => ("capability", "([", "])")
        case _                => ("view", "[", "]")
      }
      s"""  $id$open"${Graph.escape(nameOf(part))}<br><small>$kind</small>"$close:::$kind"""
    }
    val arrows                                      = for {
      (from, fromId) <- ids
      (to, toId)     <- ids
      if isLinked(from, to)
    } yield s"  $fromId --> $toId"
    (List("flowchart LR") ++ ids.map(node(_, _)) ++ arrows ++ Model.Styles).mkString("\n")
  }
}

object Model {

  /**
    * A model with these aggregates.
    */
  def apply[G <: Decider & Singleton](aggregates: G*): Model[G, Nothing] = new Model(distinctMembers(aggregates.toList), Nil)

  // By reference, since an object may override equals.
  private[puredomain] def distinctMembers[M <: AnyRef](members: List[M]): List[M] =
    members.foldLeft(List.empty[M])((kept, member) => if (kept.exists(_ eq member)) kept else kept :+ member)

  // A class that is declared in a method has a number after its name, and a space or a dash in a name is encoded.
  private[puredomain] def nameOf(part: Class[?]): String =
    part.getName.replace("$u0020", " ").replace("$minus", "-").split("[.$]").filterNot(_.forall(_.isDigit)).lastOption.getOrElse("?")

  private val Styles = List(
    Graph.style("aggregate", "#ffe08a", "#b8860b"),
    Graph.style("policy", "#d9c2f0", "#7e57b5"),
    Graph.style("view", "#bfe3b4", "#4a8b35"),
    Graph.style("capability", "#f7c0cb", "#c0566e")
  )

  /**
    * Evidence that a model lists `D`.
    */
  final class Lists[G, D] @publicInBinary private[puredomain] ()
  object Lists {
    // A macro, so that the error only says what isn't listed, without the details of the compiler's search.
    inline given lists: [G, D] => Lists[G, D] = ${ Macros.lists[G, D] }
  }

  /**
    * Evidence that an aggregate that reads a context of type `C` can be given an `X`.
    */
  final class Reads[C, X] @publicInBinary private[puredomain] (private[puredomain] val context: X <:< C)
  object Reads {
    // A macro, so that the error names the context.
    inline given reads: [C, X] => Reads[C, X] = ${ Macros.reads[C, X] }
  }
}
