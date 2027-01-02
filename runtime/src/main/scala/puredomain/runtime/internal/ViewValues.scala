package puredomain.runtime.internal

import java.time.Instant

import puredomain.{EventId, Page, View}
import puredomain.internal.{First, PageRequest}
import puredomain.runtime.{Formats, RebuildInProgress, Store}
import puredomain.runtime.Store.{Key, Row}
import puredomain.runtime.internal.Records.Content

// Commit view changes and task progress together so each event is folded once.
final private[runtime] class ViewValues[K, A](formats: Formats.View[K, A], store: Store, queues: Queues) {
  val view: View[K, A] = formats.view

  private val name: String = formats.versionName
  private var fillers      = List.empty[Rebuild]

  def rebuilds: List[Rebuild] = fillers

  def read(key: K): A = {
    checkFilled()
    val at = keyOf(key)
    valueIn(store.get(Set(at)).get(at).flatMap(row => Content.in(row.text)))
  }

  def read[B](page: PageRequest[?], group: Option[First[K]], entry: (K, A) -> B): Page[B] = {
    checkFilled()
    Pages.read(store, Keys.pages(name, group.map(encodeFirst)), Keys.values(name), page) { (_, content) =>
      Some(entry(formats.key.decode(content.id), formats.value.decode(content.json)))
    }
  }

  private def encodeFirst(first: First[K]): String = Keys.ascii(formats.group.encode(first))

  private def checkFilled(): Unit = if (!rebuilds.forall(_.isOver)) throw RebuildInProgress(formats.name)

  // Include the aggregate in the task name so only nodes that read this source handle its events.
  final class Reader[I, S, Ev](source: Formats.Aggregate[?, I, S, Ev, ?]) {
    private val folds   = source.handlers(view.on)
    private val fills   = source.stateHandlers(view.fill)
    private val history = Option.when(source.evolution.nonEmpty)(source.name)

    val task: Task =
      new Task(view, List("events", name, source.name), history)(
        id => s"Folding the events of ${source.name} $id into ${formats.name}",
        text => Records.batch.decode(text).time
      )((turn, _) => finish(turn): Unit)

    val rebuild: Rebuild = new Rebuild(store, name, source, task, unfilled = Option.when(fills.isEmpty)(formats.name))(finish)
    fillers ::= rebuild

    // An event only has its id once it is saved.
    def matches(event: (I, Ev), time: Instant): Boolean = folds.exists(_(event)(EventId(time, "")).isDefined)

    // Serialize local changes to the same key to avoid conflicts within this runtime.
    private def finish(turn: Task.Turn): Boolean = {
      val changes = fold(turn)
      queues.run(changes.keySet.map(rowOf)) {
        // The runtime may have been closed while this waited.
        turn.running.proceed()
        turn.finish(others = save(changes))
      }
    }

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
  }

  // The earliest rank determines the key's position even if events arrive out of order.
  final private class Change(val key: K, val rank: String, val change: A -> A)

  private def rowOf(key: String): Key = Keys.of(Keys.values(name), key)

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
      val moves   = Write.move(old.toSet.flatMap(rank => pages.map(Key(_, rank))), pages.map(Key(_, rank)).toSet, row.id)
      Write.change(row, before.fold(0L)(_.version), Content(Some(rank), key, json).text) ++ moves
    })
  }

  private def encodeKey(key: K): String = Keys.ascii(formats.key.encode(key))

  private def keyOf(key: K): Key = rowOf(encodeKey(key))

  private def valueIn(content: Option[Content]): A = content.fold(view.initial)(content => formats.value.decode(content.json))
}
