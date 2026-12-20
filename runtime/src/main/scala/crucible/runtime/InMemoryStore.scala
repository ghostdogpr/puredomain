package crucible.runtime

import scala.collection.immutable.TreeSeqMap
import scala.concurrent.duration.FiniteDuration

import crucible.runtime.Store.*

/**
  * A store in memory, whose wake times are in the milliseconds of `clock`.
  */
final private[crucible] class InMemoryStore(clock: () -> Long) extends Store {
  import InMemoryStore.*

  @volatile private var data = Data(Map.empty, TreeSeqMap.empty)

  def get(partition: Partition, keys: Set[Key]): Map[Key, Value] = {
    val current = data
    keys.flatMap { key =>
      val cell = current.cell(partition, key)
      cell.value.map(text => key -> Value(cell.version, text))
    }.toMap
  }

  def read(partition: Partition, stream: Key, after: Long, limit: Int): Vector[Entry] =
    Cell.after(after, data.cell(partition, stream).entries).take(limit)

  // One write or take at a time, since a take that looks at many keys would be done again for ever while others write.
  def write(partition: Partition, changes: Map[Key, Change]): Boolean = synchronized {
    val isExpected = changes.forall((key, change) => change.expect.forall(_ == data.cell(partition, key).version))
    if (isExpected) {
      val now = clock()
      data = changes.foldLeft(data) {
        case (current, (key, change)) =>
          val at   = (partition, key)
          val time = current.wakes.get(at)
          val next = change.wake match {
            case None                      => time
            case Some(Wake.Start)          => time.orElse(Some(now))
            case Some(Wake.Advance(delay)) => Some(time.fold(now + delay.toMillis)(_.min(now + delay.toMillis)))
            case Some(Wake.Set(delay))     => delay.map(now + _.toMillis)
          }
          Data(current.cells.updated(at, current.cell(partition, key).write(change)), next.fold(current.wakes - at)(current.wakes.updated(at, _)))
      }
    }
    isExpected
  }

  def take(keys: Set[Key], lease: FiniteDuration): Option[Claim] = synchronized {
    val current = data
    val now     = clock()
    current.wakes.iterator.filter { case ((_, key), time) => time <= now && keys.contains(key) }.minByOption(_._2).map {
      case (at @ (partition, key), _) =>
        val before = current.cell(partition, key)
        val cell   = before.copy(version = before.version + 1)
        // Removed first, so that it comes after the others that are due at the same time, even if it is always due.
        data = Data(current.cells.updated(at, cell), (current.wakes - at).updated(at, now + lease.toMillis))
        Claim(partition, key, cell.version, cell.value)
    }
  }

  /**
    * When the next key can be taken, which is in the past if one can be taken now.
    */
  def nextWake: Option[Long] = data.wakes.valuesIterator.minOption
}

private[crucible] object InMemoryStore {

  /**
    * What a key has besides its wake time.
    */
  final private case class Cell(version: Long, value: Option[String], entries: Vector[Entry]) {
    def write(change: Change): Cell =
      Cell(
        version + change.put.size + change.append.size,
        change.put.orElse(value),
        Cell.after(change.trim.getOrElse(0L), entries ++ change.append.zipWithIndex.map((text, i) => Entry(version + i + 1, text)))
      )
  }

  private object Cell {
    val Empty: Cell = Cell(0L, None, Vector.empty)

    // The positions follow each other, so it doesn't look at the entries that it drops.
    def after(position: Long, entries: Vector[Entry]): Vector[Entry] =
      entries.drop(entries.headOption.fold(0L)(first => position - first.position + 1).max(0L).min(entries.size).toInt)
  }

  // The wake times are in the order in which they were added, so that a test runs in the same order each time.
  final private case class Data(cells: Map[(Partition, Key), Cell], wakes: TreeSeqMap[(Partition, Key), Long]) {
    def cell(partition: Partition, key: Key): Cell = cells.getOrElse((partition, key), Cell.Empty)
  }
}
