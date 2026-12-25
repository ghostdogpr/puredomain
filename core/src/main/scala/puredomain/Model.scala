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

  // Here and below, Singleton keeps the union of the types of the objects, which the compiler would otherwise widen.

  /**
    * Adds views and policies to this model.
    */
  def apply[V <: Subscriber & Singleton](subscribers: V*): Model[G, W | V] =
    new Model(aggregates, Model.distinctMembers(this.subscribers ++ subscribers))
}
object Model {

  /**
    * A model with these aggregates.
    */
  def apply[G <: Decider & Singleton](aggregates: G*): Model[G, Nothing] = new Model(distinctMembers(aggregates.toList), Nil)

  // By reference, since an object may override equals.
  private[puredomain] def distinctMembers[M <: AnyRef](members: List[M]): List[M] =
    members.foldLeft(List.empty[M])((kept, member) => if (kept.exists(_ eq member)) kept else kept :+ member)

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
