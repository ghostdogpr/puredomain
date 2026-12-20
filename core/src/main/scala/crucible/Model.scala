package crucible

import scala.annotation.publicInBinary
import scala.language.experimental.safe

import crucible.internal.Macros

/**
  * A domain: the aggregates and state machines `G` that it lists, and its views and policies `W`. A runtime runs the
  * model and only reaches what it lists:
  * {{{
  * val Shop = Model(Inventory, Order, Delivery)(Sales, Billing)
  * }}}
  * The views and policies follow in a second argument list, which a model without any leaves out. Listing an aggregate, a
  * view or a policy twice is the same as listing it once.
  */
final class Model[G <: Decider, W <: Subscriber] private (
  val aggregates: List[Decider],
  private[crucible] val subscribers: List[W]
) extends caps.Pure {

  /**
    * The model that also lists `subscribers`, its views and policies. The `Singleton` bound keeps `V`, the union of
    * their types, from being widened.
    */
  def apply[V <: Subscriber & Singleton](subscribers: V*): Model[G, W | V] =
    new Model(aggregates, Model.distinctMembers(this.subscribers ++ subscribers))
}
object Model {

  /**
    * The model that lists `aggregates`. The `Singleton` bound keeps `G`, the union of their types, from being widened.
    */
  def apply[G <: Decider & Singleton](aggregates: G*): Model[G, Nothing] = new Model(distinctMembers(aggregates.toList), Nil)

  // Members are compared by reference, since an object may override equals.
  private[crucible] def distinctMembers[M <: AnyRef](members: List[M]): List[M] =
    members.foldLeft(List.empty[M])((kept, member) => if (kept.exists(_ eq member)) kept else kept :+ member)

  /**
    * Shows that a model whose aggregates, or whose views and policies, are `G` lists `D`, so that a runtime reaches it.
    */
  final class Lists[G, D] @publicInBinary private[crucible] ()
  object Lists {
    // A macro, so that the error names what isn't listed without the compiler's account of its search.
    inline given lists: [G, D] => Lists[G, D] = ${ Macros.lists[G, D] }
  }

  /**
    * Shows that an aggregate or a state machine that reads a context of type `C` can be given an `X`, so that a command or a
    * query is sent with the context that it reads.
    */
  final class Reads[C, X] @publicInBinary private[crucible] (private[crucible] val context: X <:< C)
  object Reads {
    // A macro, so that the error names the context that is read.
    inline given reads: [C, X] => Reads[C, X] = ${ Macros.reads[C, X] }
  }
}
