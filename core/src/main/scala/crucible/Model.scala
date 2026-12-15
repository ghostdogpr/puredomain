package crucible

import scala.annotation.implicitNotFound
import scala.language.experimental.safe

/**
  * A domain: the aggregates and state machines `G` that it lists, and its views `W`. Their commands and queries come
  * with a context of type `C`, such as who sends them. A runtime runs the model and only reaches what it lists:
  * {{{
  * val Shop = Model[Customer](Inventory, Order, Delivery)(Sales)
  * }}}
  * Each aggregate names the context it reads in its header, such as `Aggregate[OrderId, Customer]`. A model only lists
  * the aggregates that read its context or a supertype of it, such as `Any` for one that reads none. When the context
  * is `Unit`, the runtime takes commands and queries without one. The views follow in a second argument list, which a
  * model without views leaves out.
  */
final class Model[C, G <: Model.Member[C], W <: View[?, ?]] private (
  val aggregates: List[Model.Member[C]],
  private[crucible] val views: List[W]
) {

  /**
    * The model that also lists `views`. The `Singleton` bound keeps `V`, the union of their types, from being widened.
    */
  def apply[V <: View[?, ?] & Singleton](views: V*): Model[C, G, W | V] = new Model(aggregates, this.views ++ views)
}
object Model {

  /**
    * An aggregate or a state machine that a model with the context `C` can list, because it reads `C` or a supertype.
    */
  type Member[C] = Decider { type Context >: C }

  /**
    * Starts the model whose context is of type `C`. The next argument list names its aggregates.
    */
  def apply[C]: Listing[C] = new Listing[C]

  final class Listing[C] private[Model] () {

    /**
      * The model that lists `aggregates`, which must each read `C` or a supertype. The `Singleton` bound keeps `G`, the
      * union of their types, from being widened.
      */
    def apply[G <: Decider & Singleton](aggregates: G*)(using reads: G <:< Member[C]): Model[C, G & Member[C], Nothing] =
      new Model(reads.liftCo[List](aggregates.toList), Nil)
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
