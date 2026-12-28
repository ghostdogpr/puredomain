package puredomain.runtime

import scala.collection.immutable.{TreeMap, TreeSeqMap}
import scala.concurrent.duration.{DurationLong, FiniteDuration}

import puredomain.runtime.Store.*

// `clock` gives the time in milliseconds.
final private[puredomain] class InMemoryStore(clock: () -> Long) extends Store {
  import InMemoryStore.{*, given}

  @volatile private var data = Data(TreeMap.empty, TreeSeqMap.empty)

  def get(keys: Set[Key]): Map[Key, Value] = {
    val current = data
    keys.iterator.map(key => key -> current.cell(key).value).filter(_._2.version > 0).toMap
  }

  def read(stream: Key, after: Long, limit: Int): Vector[Entry] = Cell.after(after, data.cell(stream).entries).take(limit)

  def list(name: String, group: Option[String], isReversed: Boolean, after: Option[String], limit: Int): Vector[Line] = {
    val order = if (isReversed) Ordering.String.reverse else Ordering.String
    val lines = data.called(name).collect {
      case (key, Cell(Value(_, value, Some(rank)), _, own)) if group.forall(own.contains) && after.forall(order.lt(_, rank)) =>
        Line(key.id, rank, value)
    }
    lines.toVector.sortBy(_.rank)(using order).take(limit)
  }

  // Writes and takes run one at a time, since a take that tried again after each write could go on forever.
  def write(changes: Map[Key, Change], remove: Set[String]): Boolean = synchronized {
    val isExpected = changes.forall((key, change) => change.expect.forall(_ == data.cell(key).value.version))
    if (isExpected) {
      val now  = clock()
      val keys = remove.flatMap(data.called(_).map(_._1))
      val rest = Data(data.cells -- keys, data.wakes -- keys)
      data = changes.foldLeft(rest) {
        case (current, (key, change)) =>
          val times = current.wakes.get(key)
          val next  = change.wake.fold(times)(Times.after(times, _, now))
          Data(current.cells.updated(key, current.cell(key).write(change)), next.fold(current.wakes - key)(current.wakes.updated(key, _)))
      }
    }
    isExpected
  }

  def take(names: Set[String], lease: FiniteDuration, limit: Int): Vector[Claim] = synchronized {
    val now    = clock()
    val ready  = data.wakes.iterator.filter((key, times) => times.wake <= now && names.contains(key.name)).toVector.sortBy(_._2.wake)
    var next   = data
    val claims = ready.take(limit).map { (key, times) =>
      val cell  = next.cell(key)
      val value = cell.value.copy(version = cell.value.version + 1)
      // Moves the key after those that are ready at the same time, so that one that is always ready doesn't hold them back.
      next = Data(next.cells.updated(key, cell.copy(value = value)), (next.wakes - key).updated(key, times.copy(wake = now + lease.toMillis)))
      Claim(key, value)
    }
    data = next
    claims
  }

  def lag(names: Set[String]): FiniteDuration = {
    val now = clock()
    data.wakes.iterator.collect { case (key, times) if names.contains(key.name) => now - times.due }.foldLeft(0L)(_.max(_)).millis
  }

  def ids(name: String): Vector[String] = Vector.empty

  def withFormats(formats: Formats[?, ?]): InMemoryStore = this

  // The earliest wake time, which is in the past if a key can be taken now.
  def nextWake: Option[Long] = data.wakes.valuesIterator.map(_.wake).minOption
}

private[puredomain] object InMemoryStore {
  final private case class Cell(value: Value, entries: Vector[Entry], group: Option[String]) {
    def write(change: Change): Cell =
      Cell(
        Value(
          value.version + change.put.size + (if (change.clear) 1 else 0) + change.append.size,
          if (change.clear) None else change.put.orElse(value.text),
          (value.rank ++ change.rank.map(_.text)).minOption
        ),
        Cell.after(change.trim.getOrElse(0L), entries ++ change.append.zipWithIndex.map((text, i) => Entry(value.version + i + 1, text))),
        change.rank.fold(group)(_.group)
      )
  }

  private object Cell {
    val Empty: Cell = Cell(Value(0L, None), Vector.empty, None)

    // The positions are consecutive, so this computes how many entries to drop.
    def after(position: Long, entries: Vector[Entry]): Vector[Entry] =
      entries.drop(entries.headOption.fold(0L)(first => position - first.position + 1).max(0L).min(entries.size).toInt)
  }

  final private case class Times(wake: Long, due: Long)

  private object Times {
    def after(current: Option[Times], change: Wake, now: Long): Option[Times] = {
      def endOf(delay: FiniteDuration): Long = now + delay.toMillis
      def orElse(time: Long): Times          = current.getOrElse(Times(time, time))
      change match {
        case Wake.Start           => Some(orElse(now))
        case Wake.Advance(delay)  =>
          val (end, times) = (endOf(delay), orElse(endOf(delay)))
          Some(Times(times.wake.min(end), times.due.min(end)))
        case Wake.Set(delay)      => delay.map(endOf).map(end => Times(end.max(now), end.max(orElse(now).due)))
        case Wake.Postpone(delay) => Some(orElse(endOf(delay)).copy(wake = endOf(delay)))
      }
    }
  }

  private given Ordering[Key] = Ordering.by(key => (key.name, key.id))

  // A TreeSeqMap keeps the keys in the order in which they were added, so that a test always runs in the same order.
  final private case class Data(cells: TreeMap[Key, Cell], wakes: TreeSeqMap[Key, Times]) {
    def cell(key: Key): Cell = cells.getOrElse(key, Cell.Empty)

    def called(name: String): Iterator[(Key, Cell)] = cells.rangeFrom(Key(name, "")).iterator.takeWhile(_._1.name == name)
  }
}
