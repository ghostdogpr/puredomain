package crucible

import java.time.Instant

import scala.annotation.implicitNotFound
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
  *     case (_, Order.Event.Paid(items)) =>
  *       items.foreach((sku, quantity) => at(sku)(_.sell(quantity)))
  *   }
  * }
  * }}}
  * `from` matches the events of one aggregate with the id of the instance that emitted each, and ignores the events
  * that it doesn't match. When several folds combined with `orElse` match an event, only the first one folds it. An
  * event can change several keys, with a call of `at` for each. A model lists its views after its aggregates, as in
  * `Model(Inventory, Order)(Sales)`, and a caller reads the value of a key as `Sales(tea)`. A case can read the `time` at
  * which the event was emitted.
  *
  * A runtime folds the events of each instance in the order the instance emitted them. A view must not rely on the order
  * of the events of different instances, which a runtime doesn't keep. A view that needs such an order keeps its own
  * ordering key, such as the `time` of its events.
  *
  * When a view is added to a model, a runtime fills it from the history of the [[EventSourced]] aggregates that it reads. The
  * other aggregates keep no history, so it only gets the events that they emit from then on.
  */
trait View[K, V] extends Subscriber {
  final type Key    = K
  final type Value  = V
  final type Source = Subscriber.Source[Instant -> Option[Vector[(K, V -> V)]]]

  /**
    * The value of a key that no event changed.
    */
  def initial: V

  /**
    * The version of what this view computes. Raise it when `on` or `initial` changes, as in `override val version = 2`, and a
    * runtime computes the view again from the history of the aggregates that it reads, which must all be [[EventSourced]].
    *
    * It only goes up, because a server only updates the version that it runs. Raise it again to go back to the older code, or to
    * bring back a version that servers have run without.
    */
  def version: Int = 1

  /**
    * The read of the value of `key`, as in `Sales(tea)`.
    */
  final def apply(key: K): View.Entry[this.type] = new View.Entry[this.type](this)(key)

  /**
    * Folds the events of `aggregate` that `fold` matches, with the id of the instance that emitted each.
    */
  final protected def from(aggregate: Decider)(
    fold: (changes: View.Changes[K, V], time: Instant) ?-> PartialFunction[(aggregate.Id, aggregate.Event), Unit]^{changes}
  ): Subscriber.Sources[Source] = new Subscriber.Sources[Source](List(new Subscriber.Source(aggregate)({ event => time =>
    given Instant          = time
    val (changes, matched) = Writer[(K, V -> V), Option[Unit]](fold.lift(event))
    matched.map(_ => changes)
  })))

  /**
    * Changes the value of `key` with `change`.
    */
  final protected def at(key: K)(change: V -> V)(using changes: View.Changes[K, V]): Unit = changes.write((key, change))

  /**
    * The time at which the event that is folded was emitted, which is the `now` of the command that emitted it.
    */
  final protected def time(using @implicitNotFound("time can only be read inside the cases of a view's from.") time: Instant): Instant = time
}

object View {

  /**
    * What folding an event can do: change the values of keys.
    */
  type Changes[K, V] = Writer[(K, V -> V)]

  /**
    * The read of the value of one key of the view `W`, which a runtime reads.
    */
  final class Entry[+W <: View[?, ?]] private[crucible] (val view: W)(val key: view.Key)
}
