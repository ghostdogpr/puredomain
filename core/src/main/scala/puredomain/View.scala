package puredomain

import java.time.Instant

import scala.annotation.implicitNotFound
import scala.language.experimental.safe

import purelogic.Writer

/**
  * A read model, which folds events into a value of type `V` for each key of type `K`:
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
  * A caller reads the value of a key with `shop.read(Sales(tea))`. An event that no case matches is ignored, and one
  * that several cases match is only folded by the first one.
  *
  * The events of one instance are folded in the order in which they were emitted. The events of different instances can
  * come in any order, and their times can be equal or come from different clocks.
  *
  * When a view is added to a model, a runtime fills it from the history of the [[EventSourced]] aggregates that it
  * reads. The other aggregates have no history, so the view only gets the events that they emit from then on.
  */
trait View[K, V] extends Subscriber {
  final type Key    = K
  final type Value  = V
  final type Source = Subscriber.Source[Instant -> Option[Vector[(K, V -> V)]]]

  /**
    * The value of a key that no event has changed.
    */
  def initial: V

  /**
    * The version of what this view computes. Raise it when `on` or `initial` changes, as in `override val version = 2`,
    * and a runtime computes the view again from the history. All the aggregates that the view reads must then be
    * [[EventSourced]].
    *
    * Never go back to a version that runtimes have stopped running, since a runtime only updates the version that it
    * runs. To restore older code, raise the version again.
    */
  def version: Int = 1

  /**
    * The entry of `key`, which a runtime reads, as in `shop.read(Sales(tea))`.
    */
  final def apply(key: K): View.Entry[this.type] = new View.Entry[this.type](this)(key)

  /**
    * Folds the events of `aggregate` that `fold` matches, each with the id of its instance.
    */
  final protected def from(aggregate: Decider)(
    fold: (changes: View.Changes[K, V], time: Instant) ?-> PartialFunction[(aggregate.Id, aggregate.Event), Unit]^{changes}
  ): Subscriber.Sources[Source] = new Subscriber.Sources[Source](List(new Subscriber.Source(aggregate)({ event => time =>
    given Instant          = time
    val (changes, matched) = Writer[(K, V -> V), Option[Unit]](fold.lift(event))
    matched.map(_ => changes)
  })))

  /**
    * Changes the value of `key`. A case can change several keys.
    */
  final protected def at(key: K)(change: V -> V)(using changes: View.Changes[K, V]): Unit = changes.write((key, change))

  /**
    * The time at which the event was emitted, which is the `now` of the command that emitted it.
    */
  final protected def time(using @implicitNotFound("time can only be read inside the cases of a view's from.") time: Instant): Instant = time
}

object View {

  /**
    * The changes that a fold makes to the values of keys.
    */
  type Changes[K, V] = Writer[(K, V -> V)]

  /**
    * One key of the view `W`, whose value a runtime reads.
    */
  final class Entry[+W <: View[?, ?]] private[puredomain] (val view: W)(val key: view.Key)
}
