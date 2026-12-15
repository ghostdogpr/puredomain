package crucible

import scala.language.experimental.safe

import purelogic.Writer

/**
  * A read model that folds the events of aggregates and state machines into a value for each key. Its header names the
  * type of its keys, `K`, and of its values, `V`. `on` says which events change which keys, and a key that no event
  * changed has the value `initial`:
  * {{{
  * object Sales extends View[Sku, Sales.Item] {
  *   final case class Item(reserved: Int, sold: Int) {
  *     def reserve(quantity: Int): Item = copy(reserved = reserved + quantity)
  *     def sell(quantity: Int): Item    = copy(sold = sold + quantity)
  *   }
  *
  *   def initial = Item(0, 0)
  *
  *   val on = from(Inventory) {
  *     case (sku, Inventory.Event.Reserved(quantity)) => at(sku)(_.reserve(quantity))
  *   } orElse from(Order) {
  *     case (_, Order.Event.Placed(_, items)) =>
  *       items.foreach((sku, quantity) => at(sku)(_.sell(quantity)))
  *   }
  * }
  * }}}
  * `from` matches the events of one aggregate with the id of the instance that emitted each, and ignores the events
  * that it doesn't match. When several folds combined with `orElse` match an event, only the first one folds it. An
  * event can change several keys, with a call of `at` for each. A model lists its views after its aggregates, as in
  * `Model[Customer](Inventory, Order)(Sales)`, and a caller reads the value of a key as `Sales(tea)`.
  *
  * A runtime folds the events of each instance in the order the instance emitted them. A view must not rely on the order
  * of the events of different instances, which can change, as when the view is rebuilt. A view that needs such an order
  * keeps its own ordering key, such as a time that its events carry.
  */
trait View[K, V] extends caps.Pure {
  final type Key   = K
  final type Value = V

  /**
    * The value of a key that no event changed.
    */
  def initial: V

  /**
    * The events that the view folds, from each aggregate, combined with `orElse`.
    */
  def on: View.Fold[K, V]

  /**
    * The read of the value of `key`, as in `Sales(tea)`.
    */
  final def apply(key: K): View.Entry[this.type] = new View.Entry[this.type](this)(key)

  /**
    * Folds the events of `aggregate` that `fold` matches, with the id of the instance that emitted each.
    */
  final protected def from(aggregate: Decider)(
    fold: (changes: View.Changes[K, V]) ?-> PartialFunction[(aggregate.Id, aggregate.Event), Unit]^{changes}
  ): View.Fold[K, V] = new View.Fold(List(new View.From[K, V](aggregate)(fold)))

  /**
    * Changes the value of `key` with `change`.
    */
  final protected def at(key: K)(change: V -> V)(using changes: View.Changes[K, V]): Unit = changes.write((key, change))
}

object View {

  /**
    * What folding an event can do: change the values of keys.
    */
  type Changes[K, V] = Writer[(K, V -> V)]

  /**
    * The events that a view folds. Combine those of several aggregates with `orElse`.
    */
  final class Fold[K, V] private[crucible] (private[crucible] val sources: List[From[K, V]]) {
    infix def orElse(other: Fold[K, V]): Fold[K, V] = new Fold(sources ++ other.sources)
  }

  /**
    * The events of one aggregate that a view folds.
    */
  final private[crucible] class From[K, V](val source: Decider)(
    fold: (changes: Changes[K, V]) ?-> PartialFunction[(source.Id, source.Event), Unit]^{changes}
  ) {

    /**
      * The changes that the event `event` of the instance whose id is `id` makes, or `None` if the fold doesn't match it.
      */
    def changes(id: source.Id, event: source.Event): Option[Vector[(K, V -> V)]] = {
      val (written, matched) = Writer[(K, V -> V), Option[Unit]](fold.lift((id, event)))
      matched.map(_ => written)
    }
  }

  /**
    * The read of the value of one key of the view `W`, which a runtime reads.
    */
  final class Entry[+W <: View[?, ?]] private[crucible] (val view: W)(val key: view.Key)
}
