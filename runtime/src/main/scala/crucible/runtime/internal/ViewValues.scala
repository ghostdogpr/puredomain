package crucible.runtime.internal

import crucible.View
import crucible.runtime.{Formats, Store}
import crucible.runtime.Store.*

/**
  * Reads and folds the values of `view`. Each key has its own partition, with its value and, for each instance, the position of the
  * last entry that it has folded, so that events that are delivered again are skipped.
  */
final private[runtime] class ViewValues[K, A](formats: Formats.View[K, A], store: Store, leases: Leases) {
  private type Fold[I, Ev] = ((I, Ev)) -> Option[Vector[(K, A -> A)]]

  val view: View[K, A] = formats.view

  private val value: Key = Records.key("value")

  def read(key: K): A = valueIn(store.get(partitionOf(key), Set(value)))

  /**
    * Folds the events of `source`, and tells those that a fold matches. Its task is named after both, so that a runtime whose version of
    * the view doesn't read this aggregate leaves its events to the others.
    */
  def task[I, Ev](source: Formats.Aggregate[?, ?, I, ?, Ev, ?]): (task: Task, matches: ((I, Ev)) -> Boolean) = {
    val folds = source.handlers(view.on)
    val task  =
      new Task(List("events", formats.name, source.name), runsApart = false)(id => s"Folding the events of ${source.name} $id into ${formats.name}")(
        fold(source, folds, _)
      )
    (task = task, matches = event => folds.exists(_(event).isDefined))
  }

  /**
    * Folds the events of `turn`, each with the first of `folds` that matches it. It stops at the first key that another runtime
    * changes meanwhile, and the turn is released.
    */
  private def fold[I, Ev](source: Formats.Aggregate[?, ?, I, ?, Ev, ?], folds: List[Fold[I, Ev]], turn: Task.Turn): Unit = {
    val id       = source.id.decode(turn.partition.id)
    val events   = turn.entries.flatMap(entry => Records.events.decode(entry.text).map(event => (entry.position, source.event.decode(event))))
    val changes  = events.flatMap { (position, event) =>
      val matches = folds.iterator.flatMap(_((id, event)))
      matches.take(1).flatMap(_.map((key, change) => (position = position, key = key, change = change)))
    }
    // It comes after the value in the order of the keys, so that a store that writes them in this order finds first that the value has changed.
    val position = Records.key("value-position", turn.partition.name, turn.partition.id)
    val isDone   = changes.groupBy(c => partitionOf(c.key)).forall { (partition, changes) =>
      // A fold can change many keys, and the steps renew no lease meanwhile.
      leases.renew(Some(turn.claim)): Unit
      val current = store.get(partition, Set(value, position))
      val last    = current.get(position).fold(0L)(v => Records.position.decode(v.text))
      val next    = changes.filter(_.position > last)
      next.lastOption.forall { latest =>
        val result = next.foldLeft(valueIn(current))((value, c) => c.change(value))
        // Each fold writes the value, so its version also tells whether another runtime folded the same events.
        val change = Change(expect = Some(current.get(value).fold(0L)(_.version)), put = Some(formats.value.encode(result)))
        store.write(partition, Map(value -> change, position -> Change(put = Some(Records.position.encode(latest.position)))))
      }
    }
    if (isDone) turn.finish() else turn.release()
  }

  private def partitionOf(key: K): Partition = Partition(s"view/${formats.name}", formats.key.encode(key))

  private def valueIn(current: Map[Key, Value]): A = current.get(value).fold(view.initial)(v => formats.value.decode(v.text))
}
