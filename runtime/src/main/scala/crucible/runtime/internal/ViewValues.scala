package crucible.runtime.internal

import java.time.Instant

import scala.annotation.tailrec

import crucible.View
import crucible.runtime.{Formats, RebuildInProgress, Store}
import crucible.runtime.Store.*
import crucible.runtime.internal.Records.Progress

/**
  * Reads and folds the values of `view`. Each key has its own partition, with its value and, for each instance, the position of the
  * last entry that it has folded, so that events that are folded again are skipped. Each version of the view has its own values and tasks.
  */
final private[runtime] class ViewValues[K, A](formats: Formats.View[K, A], store: Store, leases: Leases) {
  val view: View[K, A] = formats.view

  private val name: String = s"${formats.name}/${view.version}"
  private val value: Key   = Records.key("value")
  // Each reader of an event-sourced aggregate adds one, before the first read.
  private var rebuilds     = List.empty[Rebuild]

  def read(key: K): A = {
    if (!rebuilds.forall(_.isOver)) throw RebuildInProgress(formats.name)
    valueIn(store.get(partitionOf(key), Set(value)))
  }

  /**
    * What fills the view from the histories that were there before it.
    */
  def passes: List[Task] = rebuilds.flatMap(_.passes)

  /**
    * Folds the events of `source`, and tells those that a fold matches. Its task is named after both, so that a runtime whose version of
    * the view doesn't read this aggregate leaves its events to the others.
    */
  final class Reader[I, Ev](source: Formats.Aggregate[?, I, ?, Ev, ?]) {
    private val folds   = source.handlers(view.on)
    private val history = Option.when(source.state.isLeft)(Records.history)

    val task: Task =
      new Task(List("events", name, source.name), runsApart = false, history)(id => s"Folding the events of ${source.name} $id into ${formats.name}")(
        turn => if (fold(turn.claim, turn.partition, turn.entries)) turn.finish() else turn.release()
      )

    rebuilds ++= history.map(_ => new Rebuild(store, source.name, name)(foldHistory))

    def matches(event: (I, Ev), time: Instant): Boolean = folds.exists(_(event)(time).isDefined)

    /**
      * Folds the history of `instance` from what `task` has folded, which can go on at the same time.
      */
    private def foldHistory(claim: Claim, instance: Partition): Unit = {
      val progress = store.get(instance, Set(task.key)).get(task.key).map(value => Records.progress.decode(value.text))

      @tailrec def foldAfter(position: Long): Long = {
        // The view may match none of these entries.
        leases.renewDuring(claim)
        val entries = store.read(instance, Records.history, position, Task.Most)
        val last    = entries.lastOption.fold(position)(_.position)
        if (!fold(claim, instance, entries)) foldAfter(position)
        else if (entries.size == Task.Most) foldAfter(last)
        else last
      }

      val position = foldAfter(progress.fold(0L)(_.position))
      // So that the next event doesn't make the task read the whole history again. It can't change the progress of one that was taken.
      if (progress.isEmpty)
        store.write(instance, Map(task.key -> Change(Some(0L), Some(Records.progress.encode(Progress(position, 0, Vector.empty)))))): Unit
    }

    /**
      * Folds the events in `entries`, those of `instance`, each with the first of `folds` that matches it. It stops at the first key that
      * is changed meanwhile, and returns whether there was none.
      */
    private def fold(claim: Claim, instance: Partition, entries: Vector[Entry]): Boolean = {
      val id       = source.id.decode(instance.id)
      val events   = entries.flatMap { entry =>
        val batch = Records.batch.decode(entry.text)
        batch.events.map(event => (entry.position, Instant.ofEpochMilli(batch.time), source.event.decode(event)))
      }
      val changes  = events.flatMap { (position, time, event) =>
        val matches = folds.iterator.flatMap(_((id, event))(time))
        matches.take(1).flatMap(_.map((key, change) => (position = position, key = key, change = change)))
      }
      // It comes after the value in the order of the keys, so that a store that writes them in this order finds first that the value has changed.
      val position = Records.key("value-position", instance.name, instance.id)
      changes.groupBy(c => partitionOf(c.key)).forall { (partition, changes) =>
        // A fold can change many keys, and the steps renew no lease meanwhile.
        leases.renewDuring(claim)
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
    }
  }

  private def partitionOf(key: K): Partition = Partition(s"view/$name", formats.key.encode(key))

  private def valueIn(current: Map[Key, Value]): A = current.get(value).fold(view.initial)(v => formats.value.decode(v.text))
}
