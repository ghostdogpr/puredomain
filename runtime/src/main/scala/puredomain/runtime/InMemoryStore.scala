package puredomain.runtime

import scala.collection.immutable.{TreeMap, TreeSeqMap}
import scala.concurrent.duration.FiniteDuration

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

  def list(name: String, after: Option[String], limit: Int): Vector[String] = {
    val keys = data.cells.rangeFrom(Key(name, after.getOrElse(""))).iterator.takeWhile(_._1.name == name)
    keys.collect { case (key, cell) if !after.contains(key.id) && cell.value.version > 0 => key.id }.take(limit).toVector
  }

  // Writes and takes run one at a time, since a take that tried again after each write could go on forever.
  def write(changes: Map[Key, Change], remove: Option[String]): Boolean = synchronized {
    val isExpected = changes.forall((key, change) => change.expect.forall(_ == data.cell(key).value.version))
    if (isExpected) {
      val now  = clock()
      val rest = remove.fold(data) { name =>
        val keys = list(name, None, Int.MaxValue).map(Key(name, _))
        Data(data.cells -- keys, data.wakes -- keys)
      }
      data = changes.foldLeft(rest) {
        case (current, (key, change)) =>
          val time = current.wakes.get(key)
          val next = change.wake match {
            case None                      => time
            case Some(Wake.Start)          => time.orElse(Some(now))
            case Some(Wake.Advance(delay)) => Some(time.fold(now + delay.toMillis)(_.min(now + delay.toMillis)))
            case Some(Wake.Set(delay))     => delay.map(now + _.toMillis)
          }
          Data(current.cells.updated(key, current.cell(key).write(change)), next.fold(current.wakes - key)(current.wakes.updated(key, _)))
      }
    }
    isExpected
  }

  def take(names: Set[String], lease: FiniteDuration, limit: Int): Vector[Claim] = synchronized {
    val now    = clock()
    val due    = data.wakes.iterator.filter((key, time) => time <= now && names.contains(key.name)).toVector.sortBy(_._2)
    val claims = due.take(limit).map { (key, _) =>
      val value = data.cell(key).value
      Claim(key, value.copy(version = value.version + 1))
    }
    data = claims.foldLeft(data) {
      // Moves the key after those that are due at the same time, so that one that is always due doesn't hold them back.
      case (current, Claim(key, value)) =>
        Data(current.cells.updated(key, current.cell(key).copy(value = value)), (current.wakes - key).updated(key, now + lease.toMillis))
    }
    claims
  }

  // The earliest wake time, which is in the past if a key can be taken now.
  def nextWake: Option[Long] = data.wakes.valuesIterator.minOption
}

private[puredomain] object InMemoryStore {
  final private case class Cell(value: Value, entries: Vector[Entry]) {
    def write(change: Change): Cell =
      Cell(
        Value(value.version + change.put.size + change.append.size, change.put.orElse(value.text)),
        Cell.after(change.trim.getOrElse(0L), entries ++ change.append.zipWithIndex.map((text, i) => Entry(value.version + i + 1, text)))
      )
  }

  private object Cell {
    val Empty: Cell = Cell(Value(0L, None), Vector.empty)

    // The positions are consecutive, so this computes how many entries to drop.
    def after(position: Long, entries: Vector[Entry]): Vector[Entry] =
      entries.drop(entries.headOption.fold(0L)(first => position - first.position + 1).max(0L).min(entries.size).toInt)
  }

  private given Ordering[Key] = Ordering.by(key => (key.name, key.id))

  // A TreeSeqMap keeps the keys in the order in which they were added, so that a test always runs in the same order.
  final private case class Data(cells: TreeMap[Key, Cell], wakes: TreeSeqMap[Key, Long]) {
    def cell(key: Key): Cell = cells.getOrElse(key, Cell.Empty)
  }
}
