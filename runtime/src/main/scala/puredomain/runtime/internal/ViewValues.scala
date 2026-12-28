package puredomain.runtime.internal

import java.time.Instant

import scala.annotation.tailrec

import puredomain.{EventId, Page, View}
import puredomain.internal.{First, PageRequest}
import puredomain.runtime.{Formats, RebuildInProgress, Store}
import puredomain.runtime.Store.{Key, Row}
import puredomain.runtime.internal.Records.{Batch, Before, Content}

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
    valueIn(store.get(Set(at)).get(at).flatMap(row => Content.in(row.text)))
  }

  def read[B](page: PageRequest[?, B], group: Option[First[K]], entry: (K, A) -> B): Page[B] = {
    checkFilled()
    val size  = page.count.max(0).min(Int.MaxValue - 1)
    // Reads one more, to know whether there are others.
    val all   = store.list(Keys.pages(name, group.map(encodeFirst)), page.after.filter(Ranks.isRank), page.isNewestFirst, size + 1)
    val lines = all.take(size)
    Page(
      lines.flatMap((_, row) => Content.in(row.text)).map(line => entry(formats.key.decode(line.id), formats.value.decode(line.json))),
      lines.lastOption.filter(_ => all.sizeIs > size).map(_._1)
    )
  }

  private def encodeFirst(first: First[K]): String = Keys.ascii(formats.group.encode(first))

  private def checkFilled(): Unit = if (!rebuilds.forall(_.isOver)) throw RebuildInProgress(formats.name)

  // Folds the events of one aggregate into the view. The task has the name of both, so a runtime whose version of the
  // view doesn't read this aggregate leaves its events to the others.
  final class Reader[I, S, Ev](source: Formats.Aggregate[?, I, S, Ev, ?]) {
    private val folds   = source.handlers(view.on)
    private val fills   = source.stateHandlers(view.fill)
    private val history = Option.when(source.evolution.nonEmpty)(source.name)

    val task: Task =
      new Task(view, List("events", name, source.name), history)(
        id => s"Folding the events of ${source.name} $id into ${formats.name}",
        text => Records.batch.decode(text).time
      )((turn, _) => finish(turn): Unit)

    fillers ::= new Rebuild(store, formats, source, task, fills.nonEmpty)((id, rank, lease) =>
      if (history.isEmpty) fillAll(id, Some(rank), lease) else foldAll(id, lease)
    )

    // An event only has its id once it is saved.
    def matches(event: (I, Ev), time: Instant): Boolean = folds.exists(_(event)(EventId(time, "")).isDefined)

    // Folds the instance `id` while the view is being filled. The first of its entries has the state that fills the view, so
    // this adds one if there is none yet. It also saves the state again: the next write of a runtime that has cached it
    // conflicts, and this runtime then learns about the view. A row that only the application wrote gets `rank`.
    @tailrec def fillAll(id: String, rank: Option[String], running: Running): Unit = {
      val (state, head) = (stateOf(id), task.headOf(id))
      val saved         = store.get(Set(state, head))
      val delivery      = for {
        row     <- saved.get(state) if !saved.contains(head)
        content <- Content.in(row.text)
        place    = content.rank.orElse(rank).getOrElse(Ranks.ofState(running.time, id))
        batch    = Records.batch.encode(Batch(running.time, Vector.empty, Some(Before(place, content.json))))
      } yield Write
        .change(state, row.version, content.copy(rank = Some(place)).text) ++ task.delivery(id, Keys.entry(row.version + 1), Vector(batch)) ++
        Write(put = if (content.rank.isEmpty) Map(Key(Keys.instances(source.name), place) -> id) else Map.empty)
      running.proceed()
      if (delivery.forall(_.saveTo(store))) foldAll(id, running) else fillAll(id, rank, running)
    }

    @tailrec def foldAll(id: String, running: Running): Unit = {
      val turn = task.peek(store, id, Task.Most, running)
      if (turn.entries.nonEmpty && !(finish(turn) && turn.isLast)) foldAll(id, running)
    }

    // The instances that change the same value take turns, so that they only conflict with those of other runtimes.
    private def finish(turn: Task.Turn): Boolean = {
      val changes = fold(turn)
      queues.run(changes.keySet.map(rowOf)) {
        // The runtime may have been closed while this waited.
        turn.running.proceed()
        turn.finish(others = save(changes))
      }
    }

    // What the entries of `turn` do to each value. Each event is folded by the first fold that matches it.
    private def fold(turn: Task.Turn): Map[String, Vector[Change]] = {
      val instance = source.id.decode(turn.id)
      // Instances of two aggregates can have the same id.
      val origin   = Hash(Keys.join(source.name, turn.id)).take(32)
      val changes  = turn.entries.zipWithIndex.flatMap { (entry, i) =>
        val batch   = Records.batch.decode(entry.text)
        val version = Keys.versionIn(entry.id)
        val fill    = for {
          before <- batch.before.toVector if turn.progress.position == 0 && i == 0
          state   = (instance, source.state.decode(before.state))
          change <- changesIn(fills.iterator.flatMap(_(state)))(Ranks.ofFill(before.rank, _))
        } yield change
        fill ++ batch.events.zipWithIndex.flatMap { (text, index) =>
          val event   = (instance, source.event.decode(text))
          val eventId = EventId(Instant.ofEpochMilli(batch.time), s"$origin-$version-$index")
          changesIn(folds.iterator.flatMap(_(event)(eventId)))(Ranks.ofValue(batch.time, version, index, _))
        }
      }
      changes.groupBy(change => encodeKey(change.key))
    }

    private def changesIn(matches: Iterator[Vector[(K, A -> A)]])(rankOf: String => String): Vector[Change] = {
      val changes: Vector[(K, A -> A)] = matches.nextOption().getOrElse(Vector.empty)
      changes.map((key, change) => new Change(key, rankOf(encodeKey(key)), change))
    }

    private def stateOf(id: String): Key = Keys.of(source.content, id)
  }

  // A change of the value of `key`. The least of its ranks gives the place of the key in the pages.
  final private class Change(val key: K, val rank: String, val change: A -> A)

  private def rowOf(key: String): Key = Keys.of(Keys.values(name), key)

  // Each value is also in a row of the page of all the keys, and in one of the page of its group if it has one.
  private def save(changes: Map[String, Vector[Change]]): Write = {
    val current = if (changes.isEmpty) Map.empty[Key, Row] else store.get(changes.keySet.map(rowOf))
    Write.all(changes.map { (key, all) =>
      val row     = rowOf(key)
      val before  = current.get(row)
      val content = before.flatMap(row => Content.in(row.text))
      val json    = formats.value.encode(all.foldLeft(valueIn(content))((value, one) => one.change(value)))
      val old     = content.flatMap(_.rank)
      val rank    = (all.map(_.rank) ++ old).min
      val groups  = all.headOption.flatMap(one => formats.first(one.key)).map(first => Keys.pages(name, Some(encodeFirst(first))))
      val pages   = Keys.pages(name, None) :: groups.toList
      val text    = Content(Some(rank), key, json).text
      Write.change(row, before.fold(0L)(_.version), text) ++
        Write(
          put = pages.map(Key(_, rank) -> text).toMap,
          remove = old.filter(_ != rank).toSet.flatMap(old => pages.map(Key(_, old)))
        )
    })
  }

  private def encodeKey(key: K): String = Keys.ascii(formats.key.encode(key))

  private def keyOf(key: K): Key = rowOf(encodeKey(key))

  private def valueIn(content: Option[Content]): A = content.fold(view.initial)(content => formats.value.decode(content.json))
}
