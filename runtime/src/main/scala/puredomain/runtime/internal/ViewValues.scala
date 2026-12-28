package puredomain.runtime.internal

import java.time.Instant

import scala.annotation.tailrec

import puredomain.{EventId, Page, View}
import puredomain.internal.{First, PageRequest}
import puredomain.runtime.{Formats, RebuildInProgress, Store}
import puredomain.runtime.Store.*
import puredomain.runtime.internal.Records.Batch

// Reads and folds the values of one version of a view, which has its own values and tasks. The values are written with
// the progress of the task that folds them, so each event is folded once.
final private[runtime] class ViewValues[K, A](formats: Formats.View[K, A], store: Store, queues: Queues) {
  val view: View[K, A] = formats.view

  private val name: String = formats.versionName
  // Each reader adds its own one, before the first read.
  private var fillers      = List.empty[Rebuild]

  def rebuilds: List[Rebuild] = fillers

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

  // Folds the events of one aggregate into the view. The task has the name of both, so a runtime whose version of the
  // view doesn't read this aggregate leaves its events to the others.
  final class Reader[I, S, Ev](source: Formats.Aggregate[?, I, S, Ev, ?]) {
    private val folds   = source.handlers(view.on)
    private val fills   = source.stateHandlers(view.fill)
    private val history = Option.when(source.evolution.nonEmpty)(source.content)

    val task: Task =
      new Task(view, List("events", name, source.name), Task.Most, history)(
        id => s"Folding the events of ${source.name} $id into ${formats.name}",
        text => Records.batch.decode(text).time
      )((turn, _) => finish(turn): Unit)

    fillers ::= new Rebuild(store, formats, source, task, fills.nonEmpty)((id, place, lease) =>
      if (history.isEmpty) fillAll(id, place, lease) else foldAll(id, lease)
    )

    // An event only has its id once it is saved.
    def matches(event: (I, Ev), time: Instant): Boolean = folds.exists(_(event)(EventId(time, "")).isDefined)

    // Folds the instance `id` while the view is being filled. The first entry of its stream has the state that fills the
    // view, so this adds one if there is none yet. It also saves the state again: the next write of a runtime that has
    // cached it conflicts, and this runtime then learns about the view. `place` is that of a row that only the application wrote.
    @tailrec def fillAll(id: String, place: Option[Int], running: Running): Unit = {
      val (state, stream) = (stateOf(id), Key(task.streams, id))
      val saved           = store.get(Set(state, stream))
      val delivery        = for {
        value <- saved.get(state) if !saved.contains(stream)
        text  <- value.text
        rank   = Option.when(value.rank.isEmpty)(Rank(place.fold(Ranks.ofState(running.time, id))(Ranks.ofRow(_, id)), None))
      } yield task.delivery(id, Vector(Records.batch.encode(Batch(running.time, Vector.empty, Some(text))))) +
        (state -> Change(expect = Some(value.version), put = Some(text), rank = rank))
      running.proceed()
      if (delivery.forall(store.write(_))) foldAll(id, running) else fillAll(id, place, running)
    }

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
        val fill  = for {
          text   <- batch.before.toVector if entry.position == 1
          state   = (instance, source.state.decode(text))
          rank    = store.get(Set(stateOf(id))).values.flatMap(_.rank).headOption.getOrElse(Ranks.ofState(batch.time, id))
          change <- changesIn(fills.iterator.flatMap(_(state)))(Ranks.ofFill(rank, _))
        } yield change
        fill ++ batch.events.zipWithIndex.flatMap { (text, index) =>
          val event   = (instance, source.event.decode(text))
          val eventId = EventId(Instant.ofEpochMilli(batch.time), s"$origin-${entry.position}-$index")
          changesIn(folds.iterator.flatMap(_(event)(eventId)))(Ranks.ofValue(batch.time, entry.position, index, _))
        }
      }
      changes.groupMap(_.key)(_.value)
    }

    private def changesIn(matches: Iterator[Vector[(K, A -> A)]])(rankOf: String => String) = {
      val changes: Vector[(K, A -> A)] = matches.nextOption().getOrElse(Vector.empty)
      changes.map { (key, change) =>
        val at = keyOf(key)
        (key = at, value = (rank = Rank(rankOf(at.id), formats.first(key).map(formats.group.encode)), change = change))
      }
    }

    private def stateOf(id: String): Key = Key(source.content, id)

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
