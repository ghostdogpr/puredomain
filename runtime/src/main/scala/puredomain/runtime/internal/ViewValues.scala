package puredomain.runtime.internal

import java.time.Instant

import scala.annotation.tailrec

import puredomain.View
import puredomain.runtime.{Formats, RebuildInProgress, Store}
import puredomain.runtime.Store.*

// Reads and folds the values of one version of a view, which has its own values and tasks. The values are written with
// the progress of the task that folds them, so each event is folded once.
final private[runtime] class ViewValues[K, A](formats: Formats.View[K, A], store: Store, queues: Queues) {
  val view: View[K, A] = formats.view

  private val name: String = formats.versionName
  // Each reader of an event-sourced aggregate adds its rebuild, before the first read.
  private var rebuilds     = List.empty[Rebuild]

  def read(key: K): A = {
    if (!rebuilds.forall(_.isOver)) throw RebuildInProgress(formats.name)
    val at = keyOf(key)
    valueIn(store.get(Set(at)).get(at))
  }

  def passes: List[(String, Work)] = rebuilds.flatMap(_.passes)

  // Folds the events of one aggregate into the view. The task has the name of both, so a runtime whose version of the
  // view doesn't read this aggregate leaves its events to the others.
  final class Reader[I, Ev](source: Formats.Aggregate[?, I, ?, Ev, ?]) {
    private val folds   = source.handlers(view.on)
    private val history = Option.when(source.state.isLeft)(Records.history(source.name))

    val task: Task =
      new Task(view, List("events", name, source.name), Task.Most, history)(
        id => s"Folding the events of ${source.name} $id into ${formats.name}",
        text => Records.batch.decode(text).time
      )(turn => finish(turn): Unit)

    if (history.nonEmpty) rebuilds ::= new Rebuild(store, source.name, name)(foldHistory)

    def matches(event: (I, Ev), time: Instant): Boolean = folds.exists(_(event)(time).isDefined)

    // Folds the rest of the history of the instance `id` without taking the task. Another runtime can fold the same
    // events at the same time, and one of the two then conflicts.
    @tailrec private def foldHistory(id: String, lease: Leases#Lease): Unit = {
      val key     = Key(task.name, id)
      val current = store.get(Set(key)).getOrElse(key, Value(0L, None))
      task.turn(store, Claim(key, current), lease) match {
        case Some(turn) if turn.entries.nonEmpty => if (!finish(turn) || !turn.isLast) foldHistory(id, lease)
        case _                                   => ()
      }
    }

    // The instances that change the same value take turns, so that they only conflict with those of other runtimes. If
    // a value has changed meanwhile, it releases the task, which runs again at once.
    private def finish(turn: Task.Turn): Boolean = {
      val changes = fold(turn.id, turn.entries)
      val isDone  = queues.run(changes.keySet) {
        // The runtime may have been closed while this waited.
        turn.lease.proceed()
        turn.finish(others = changesOf(changes))
      }
      if (!isDone) turn.release(): Unit
      isDone
    }

    // What `entries` of the instance `id` do to each value. Each event is folded by the first fold that matches it.
    private def fold(id: String, entries: Vector[Entry]): Map[Key, Vector[A -> A]] = {
      val instance = source.id.decode(id)
      val events   = entries.flatMap { entry =>
        val batch = Records.batch.decode(entry.text)
        batch.events.map(event => (Instant.ofEpochMilli(batch.time), source.event.decode(event)))
      }
      val changes  = events.flatMap { (time, event) =>
        val matches = folds.iterator.flatMap(_((instance, event))(time))
        matches.take(1).flatMap(_.map((key, change) => (key = keyOf(key), change = change)))
      }
      changes.groupMap(_.key)(_.change)
    }

    private def changesOf(folds: Map[Key, Vector[A -> A]]): Map[Key, Change] = {
      val current = store.get(folds.keySet)
      folds.map { (key, changes) =>
        val before = current.get(key)
        val after  = changes.foldLeft(valueIn(before))((value, change) => change(value))
        key -> Change(expect = Some(before.fold(0L)(_.version)), put = Some(formats.value.encode(after)))
      }
    }
  }

  private def keyOf(key: K): Key = Key(Records.values(name), formats.key.encode(key))

  private def valueIn(current: Option[Value]): A = current.flatMap(_.text).fold(view.initial)(formats.value.decode)
}
