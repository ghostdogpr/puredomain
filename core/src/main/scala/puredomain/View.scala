package puredomain

import java.time.Instant

import scala.annotation.implicitNotFound
import scala.language.experimental.safe

import purelogic.Writer

import puredomain.internal.{PageRequest, ViewListing}

/**
  * A view folds events into a value of type `V` for each key of type `K`. Events from one instance arrive in order.
  * Events from different instances can arrive in any order.
  *
  * The runtime builds a new view from [[EventSourced]] histories and uses `fill` for aggregates that store only their
  * current state.
  */
trait View[K, V] extends Subscriber {
  final type Key    = K
  final type Value  = V
  final type Source = Subscriber.Source[EventId -> Option[Vector[(K, V -> V)]]]

  /**
    * A `fromState` handler initializes the view from one aggregate's existing instances.
    */
  final type StateSource = Subscriber.StateSource[Option[Vector[(K, V -> V)]]]

  /**
    * The value of a key that no event has changed.
    */
  def initial: V

  /**
    * Increase the version to rebuild the view after changing its definition, including when reverting a change. Never
    * reuse an older version. Each source must be [[EventSourced]] or have a `fill` handler.
    */
  def version: Int = 1

  /**
    * Initializes a new or rebuilt view from existing instances. Combine `fromState` handlers with `orElse`. Each
    * instance contributes its state once, then `on` handles subsequent events.
    */
  def fill: Subscriber.Sources[StateSource] = new Subscriber.Sources(Nil)

  /**
    * Selects one entry to read, as in `shop.read(Sales(tea))`.
    */
  final def apply(key: K): View.Entry[this.type] = new View.Entry[this.type](this)(key)

  /**
    * Lists up to `count` entries, newest first. Keys are ordered by the first event that changed them or, for `fill`,
    * by the instance's first save. Pass the page's `next` as `after` to continue.
    */
  final def newest(count: Int, after: Option[String] = None): PageRequest[ViewListing[this.type, (K, V)]] = entries.newest(count, after)

  /**
    * Lists entries in the reverse order of `newest`, starting with the oldest key.
    */
  final def oldest(count: Int, after: Option[String] = None): PageRequest[ViewListing[this.type, (K, V)]] = entries.oldest(count, after)

  private def entries: ViewListing[this.type, (K, V)] = new ViewListing[this.type, (K, V)](this)(None, (_, _))

  /**
    * Folds the events of `aggregate` that `fold` matches, each with the id of its instance.
    */
  final protected def from(aggregate: Decider)(
    fold: (changes: View.Changes[K, V], event: EventId) ?-> PartialFunction[(aggregate.Id, aggregate.Event), Unit]^{changes}
  ): Subscriber.Sources[Source] = new Subscriber.Sources[Source](List(new Subscriber.Source(aggregate)({ event => id =>
    given EventId          = id
    val (changes, matched) = Writer[(K, V -> V), Option[Unit]](fold.lift(event))
    matched.map(_ => changes)
  })))

  /**
    * Matches instance ids and states to initialize the view. Unmatched states contribute nothing.
    */
  final protected def fromState(aggregate: StateKeeper)(
    fold: (changes: View.Changes[K, V]) ?-> PartialFunction[(aggregate.Id, aggregate.State), Unit]^{changes}
  ): Subscriber.Sources[StateSource] = new Subscriber.Sources[StateSource](List(new Subscriber.StateSource(aggregate)({ state =>
    val (changes, matched) = Writer[(K, V -> V), Option[Unit]](fold.lift(state))
    matched.map(_ => changes)
  })))

  /**
    * Replaces the value of `key`.
    */
  final protected def set(key: K)(value: V)(using changes: View.Changes[K, V]): Unit = update(key)(_ => value)

  /**
    * Changes the value of `key`. A case can change several keys.
    */
  final protected def update(key: K)(change: V -> V)(using changes: View.Changes[K, V]): Unit = changes.write((key, change))

  /**
    * The time at which the event was emitted, which is the `now` of the command that emitted it.
    */
  final protected def time(
    using @implicitNotFound("time is that of an event, so it can only be read inside the cases of a view's from.") event: EventId
  ): Instant = event.time

  /**
    * Use the event id to keep a separate entry per event, as in `update((account, eventId))(_ + amount)`.
    */
  final protected def eventId(
    using @implicitNotFound("eventId is that of an event, so it can only be read inside the cases of a view's from.") event: EventId
  ): EventId = event
}

object View {
  extension [A, B, V](view: View[(A, B), V]) {

    /**
      * Selects keys whose first component is `first`, as in `shop.read(Orders.of(ann).newest(10))`. Each page pairs
      * the remaining key component with its value.
      */
    def of(first: A): ViewListing[view.type, (B, V)] = new ViewListing[view.type, (B, V)](view)(Some(first), (key, value) => (key._2, value))
  }

  /**
    * Collects changes to view entries during one fold.
    */
  type Changes[K, V] = Writer[(K, V -> V)]

  /**
    * Selects the value of one key for a runtime to read.
    */
  final class Entry[+W <: View[?, ?]] private[puredomain] (val view: W)(val key: view.Key)
}
