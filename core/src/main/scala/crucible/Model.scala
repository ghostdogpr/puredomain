package crucible

import scala.annotation.{implicitNotFound, publicInBinary}
import scala.language.experimental.safe

import crucible.internal.Macros

/**
  * A domain: the aggregates and state machines `G` that it lists, and its views and policies `W`. Their
  * commands and queries come with a context of type `C`, such as who sends them. A runtime runs the model and only
  * reaches what it lists:
  * {{{
  * val Shop = Model[Customer](Inventory, Order, Delivery)(Sales, Billing)
  * }}}
  * Each aggregate names the context it reads in its header, such as `Aggregate[OrderId, Customer]`. A model only lists
  * the aggregates that read its context, and those that read none, with `Unit`. When the model's context is `Unit`, the
  * runtime takes commands and queries without one. The views and policies follow in a second argument list, which a
  * model without any leaves out. Listing an aggregate, a view or a policy twice is the same as listing it once.
  */
final class Model[C, G <: Model.Member[C], W <: Subscriber] private (
  val aggregates: List[Model.Member[C]],
  private[crucible] val subscribers: List[W]
) extends caps.Pure {

  /**
    * The model that also lists `subscribers`, its views and policies. The `Singleton` bound keeps `V`, the union of
    * their types, from being widened.
    */
  def apply[V <: Subscriber & Singleton](subscribers: V*): Model[C, G, W | V] =
    new Model(aggregates, Model.distinctMembers(this.subscribers ++ subscribers))
}
object Model {

  /**
    * An aggregate or a state machine that a model with the context `C` can list, because it reads `C` or `Unit`.
    */
  type Member[C] = Decider { type Context = C } | Decider { type Context = Unit }

  /**
    * Starts the model whose context is of type `C`. The next argument list names its aggregates.
    */
  def apply[C]: Listing[C] = new Listing[C]

  final class Listing[C] private[Model] () {

    /**
      * The model that lists `aggregates`, which must each read `C` or `Unit`. The `Singleton` bound keeps `G`, the union
      * of their types, from being widened.
      */
    inline def apply[G <: Decider & Singleton](aggregates: G*): Model[C, G & Member[C], Nothing] =
      ${ Macros.modelOf[C, G]('aggregates) }
  }

  @publicInBinary private[crucible] def fromAggregates[C, G <: Member[C]](aggregates: List[G]): Model[C, G, Nothing] =
    new Model(distinctMembers(aggregates), Nil)

  // Members are compared by reference, since an object may override equals.
  private[crucible] def distinctMembers[M <: AnyRef](members: List[M]): List[M] =
    members.foldLeft(List.empty[M])((kept, member) => if (kept.exists(_ eq member)) kept else kept :+ member)

  /**
    * Shows that a model whose aggregates, or whose views and policies, are `G` lists `D`, so that a runtime reaches it.
    */
  final class Lists[G, D] @publicInBinary private[crucible] (private[crucible] val member: D <:< G)
  object Lists {
    // A macro, so that the error names what isn't listed without the compiler's account of its search.
    inline given lists: [G, D] => Lists[G, D] = ${ Macros.lists[G, D] }
  }

  /**
    * Shows that a model's context is `Unit`, so a runtime takes commands and queries without one.
    */
  @implicitNotFound("The model's context is of type ${C}, so each command and query is sent with one.")
  final class NoContext[C] private (val context: C)
  object NoContext {
    given NoContext[Unit] = new NoContext(())
  }
}
