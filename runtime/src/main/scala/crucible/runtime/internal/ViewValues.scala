package crucible.runtime.internal

import java.time.Instant

import scala.annotation.tailrec

import crucible.View
import crucible.runtime.{Formats, RebuildInProgress, Store}
import crucible.runtime.Store.*

/**
  * Reads and folds the values of `view`. The events of an instance are folded in the same write as the progress of the task that folds
  * them, so each is folded once. Each version of the view has its own values and tasks.
  */
final private[runtime] class ViewValues[K, A](formats: Formats.View[K, A], store: Store, background: Background) {
  val view: View[K, A] = formats.view

  private val name: String = s"${formats.name}/${view.version}"
  // Each reader of an event-sourced aggregate adds one, before the first read.
  private var rebuilds     = List.empty[Rebuild]

  def read(key: K): A = {
    if (!rebuilds.forall(_.isOver)) throw RebuildInProgress(formats.name)
    val at = keyOf(key)
    valueIn(store.get(Set(at)).get(at))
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
    private val history = Option.when(source.state.isLeft)(Records.history(source.name))

    val task: Task =
      new Task(List("events", name, source.name), runsApart = false, history)(id => s"Folding the events of ${source.name} $id into ${formats.name}")(
        turn => finish(turn): Unit
      )

    if (history.nonEmpty) rebuilds ::= new Rebuild(store, source.name, name)(foldHistory)

    def matches(event: (I, Ev), time: Instant): Boolean = folds.exists(_(event)(time).isDefined)

    /**
      * Folds what `task` hasn't folded yet in the history of the instance `id`, without taking it, so that a runtime that has the task can go
      * on at the same time. One of the two then conflicts.
      */
    @tailrec private def foldHistory(id: String): Unit = {
      val key     = Key(task.name, id)
      val current = store.get(Set(key)).getOrElse(key, Value(0L, None))
      task.turn(store, Claim(key, current), background) match {
        case Some(turn) if turn.entries.nonEmpty => if (!finish(turn) || !turn.isLast) foldHistory(id)
        case _                                   => ()
      }
    }

    // It goes on at once when a value has changed meanwhile.
    private def finish(turn: Task.Turn): Boolean = turn.finish(others = fold(turn.id, turn.entries)) || {
      turn.release()
      false
    }

    /**
      * The changes that fold the events in `entries`, those of the instance `id`, each with the first of `folds` that matches it.
      */
    private def fold(id: String, entries: Vector[Entry]): Map[Key, Change] = {
      val instance = source.id.decode(id)
      val events   = entries.flatMap { entry =>
        val batch = Records.batch.decode(entry.text)
        batch.events.map(event => (Instant.ofEpochMilli(batch.time), source.event.decode(event)))
      }
      val changes  = events.flatMap { (time, event) =>
        val matches = folds.iterator.flatMap(_((instance, event))(time))
        matches.take(1).flatMap(_.map((key, change) => (key = keyOf(key), change = change)))
      }
      val current  = store.get(changes.map(_.key).toSet)
      changes.groupBy(_.key).map { (key, changes) =>
        val before = current.get(key)
        val after  = changes.foldLeft(valueIn(before))((value, c) => c.change(value))
        key -> Change(expect = Some(before.fold(0L)(_.version)), put = Some(formats.value.encode(after)))
      }
    }
  }

  private def keyOf(key: K): Key = Key(Records.name("view", name), formats.key.encode(key))

  private def valueIn(current: Option[Value]): A = current.flatMap(_.text).fold(view.initial)(formats.value.decode)
}
