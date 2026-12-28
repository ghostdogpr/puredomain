package puredomain.runtime.internal

import java.time.Instant

import scala.annotation.tailrec

import puredomain.{EventId, Page, View}
import puredomain.internal.{First, PageRequest}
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
    checkFilled()
    val at = keyOf(key)
    valueIn(store.get(Set(at)).get(at).flatMap(_.text))
  }

  def read[B](page: PageRequest[?, B], group: Option[First[K]], entry: (K, A) -> B): Page[B] = {
    checkFilled()
    val size  = page.count.max(0).min(Int.MaxValue - 1)
    // Reads one more, to know whether there are others.
    val all   = store.list(Records.values(name), group.map(formats.group.encode), page.isNewestFirst, page.after.filter(Ranks.isOfValue), size + 1)
    val lines = all.take(size)
    Page(
      lines.map(line => entry(formats.key.decode(line.id), valueIn(line.value))),
      lines.lastOption.filter(_ => all.sizeIs > size).map(_.rank)
    )
  }

  private def checkFilled(): Unit = if (!rebuilds.forall(_.isOver)) throw RebuildInProgress(formats.name)

  def passes: List[(String, Work)] = rebuilds.flatMap(_.passes)

  // Folds the events of one aggregate into the view. The task has the name of both, so a runtime whose version of the
  // view doesn't read this aggregate leaves its events to the others.
  final class Reader[I, Ev](source: Formats.Aggregate[?, I, ?, Ev, ?]) {
    private val folds   = source.handlers(view.on)
    private val history = Option.when(source.evolution.nonEmpty)(Records.history(source.name))

    val task: Task =
      new Task(view, List("events", name, source.name), Task.Most, history)(
        id => s"Folding the events of ${source.name} $id into ${formats.name}",
        text => Records.batch.decode(text).time
      )((turn, _) => finish(turn): Unit)

    if (history.nonEmpty) rebuilds ::= new Rebuild(store, source.name, name)(foldAll)

    // An event only has its id once it is saved.
    def matches(event: (I, Ev), time: Instant): Boolean = folds.exists(_(event)(EventId(time, "")).isDefined)

    @tailrec def foldAll(id: String, running: Running): Unit = {
      val turn = task.peek(store, id, Task.Most, running)
      if (turn.entries.nonEmpty && !(finish(turn) && turn.isLast)) foldAll(id, running)
    }

    // The instances that change the same value take turns, so that they only conflict with those of other runtimes. If
    // a value has changed meanwhile, it releases the task, which runs again at once.
    private def finish(turn: Task.Turn): Boolean = {
      val changes = fold(turn.id, turn.entries)
      val isDone  = queues.run(changes.keySet) {
        // The runtime may have been closed while this waited.
        turn.running.proceed()
        turn.finish(others = changesOf(changes))
      }
      if (!isDone) turn.release(): Unit
      isDone
    }

    // What `entries` of the instance `id` do to each value. Each event is folded by the first fold that matches it.
    private def fold(id: String, entries: Vector[Entry]): Map[Key, Vector[(rank: Rank, change: A -> A)]] = {
      val instance = source.id.decode(id)
      // Instances of two aggregates can have the same id.
      val origin   = Hash(Records.name(source.name, id)).take(32)
      val changes  = entries.flatMap { entry =>
        val batch = Records.batch.decode(entry.text)
        batch.events.zipWithIndex.flatMap { (text, index) =>
          val event                        = (instance, source.event.decode(text))
          val eventId                      = EventId(Instant.ofEpochMilli(batch.time), s"$origin-${entry.position}-$index")
          val matches: Vector[(K, A -> A)] = folds.iterator.flatMap(_(event)(eventId)).nextOption().getOrElse(Vector.empty)
          matches.map { (key, change) =>
            val at   = keyOf(key)
            val rank = Rank(Ranks.ofValue(batch.time, entry.position, index, at.id), formats.first(key).map(formats.group.encode))
            (key = at, value = (rank = rank, change = change))
          }
        }
      }
      changes.groupMap(_.key)(_.value)
    }

    private def changesOf(folds: Map[Key, Vector[(rank: Rank, change: A -> A)]]): Map[Key, Change] = {
      val current = store.get(folds.keySet)
      folds.map { (key, changes) =>
        val before = current.get(key)
        val after  = changes.foldLeft(valueIn(before.flatMap(_.text)))((value, one) => one.change(value))
        key -> Change(
          expect = Some(before.fold(0L)(_.version)),
          put = Some(formats.value.encode(after)),
          rank = changes.minByOption(_.rank.text).map(_.rank)
        )
      }
    }
  }

  private def keyOf(key: K): Key = Key(Records.values(name), formats.key.encode(key))

  private def valueIn(text: Option[String]): A = text.fold(view.initial)(formats.value.decode)
}
