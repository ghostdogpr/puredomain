package crucible.runtime

import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec
import scala.collection.immutable.TreeSeqMap
import scala.concurrent.duration.FiniteDuration

import crucible.runtime.Store.*

/**
  * A store in memory, whose wake times are in the milliseconds of `clock`.
  */
final private[crucible] class InMemoryStore(clock: () -> Long) extends Store {
  import InMemoryStore.*

  private val data = new AtomicReference(Data(Map.empty, TreeSeqMap.empty))

  def get(partition: Partition, keys: Set[Key]): Map[Key, Value] = {
    val current = data.get
    keys.flatMap { key =>
      val cell = current.cell(partition, key)
      cell.value.map(text => key -> Value(cell.version, text))
    }.toMap
  }

  def read(partition: Partition, stream: Key, after: Long, limit: Int): Vector[Entry] =
    Cell.after(after, data.get.cell(partition, stream).entries).take(limit)

  def write(partition: Partition, batch: Batch): Boolean = update { data =>
    if (batch.expect.exists((key, version) => data.cell(partition, key).version != version)) (data, false)
    else {
      val now   = clock()
      val keys  = batch.put.keySet ++ batch.append.keySet ++ batch.trim.keySet
      val cells = keys.foldLeft(data) { (data, key) =>
        data.update(partition, key)(_.write(batch.put.get(key), batch.append.getOrElse(key, Vector.empty), batch.trim.getOrElse(key, 0L)))
      }
      (batch.wake.foldLeft(cells) { case (data, (key, wake)) => data.wake((partition, key), wake, now) }, true)
    }
  }

  def take(keys: Set[Key], lease: FiniteDuration): Option[Claim] = update { data =>
    val now = clock()
    data.wakes.iterator.filter { case ((_, key), time) => time <= now && keys.contains(key) }.minByOption(_._2) match {
      case Some((at @ (partition, key), _)) =>
        val next = data.update(partition, key)(cell => cell.copy(version = cell.version + 1)).wake(at, Wake.Set(Some(lease)), now)
        val cell = next.cell(partition, key)
        (next, Some(Claim(partition, key, cell.version, cell.value)))
      case None                             => (data, None)
    }
  }

  /**
    * When the next key can be taken, which is in the past if one can be taken now.
    */
  def nextWake: Option[Long] = data.get.wakes.valuesIterator.minOption

  @tailrec private def update[A](change: Data => (Data, A)): A = {
    val before     = data.get
    val (after, a) = change(before)
    if (data.compareAndSet(before, after)) a else update(change)
  }
}

private[crucible] object InMemoryStore {

  /**
    * What a key has besides its wake time.
    */
  final private case class Cell(version: Long, value: Option[String], entries: Vector[Entry]) {
    def write(put: Option[String], append: Vector[String], trim: Long): Cell =
      Cell(
        version + put.size + append.size,
        put.orElse(value),
        Cell.after(trim, entries ++ append.zipWithIndex.map((text, i) => Entry(version + i + 1, text)))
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

    def update(partition: Partition, key: Key)(change: Cell => Cell): Data =
      copy(cells = cells.updated((partition, key), change(cell(partition, key))))

    def wake(at: (Partition, Key), wake: Wake, now: Long): Data = {
      val time = wakes.get(at)
      val next = wake match {
        case Wake.Start          => time.orElse(Some(now))
        case Wake.Advance(delay) => Some(time.fold(now + delay.toMillis)(_.min(now + delay.toMillis)))
        case Wake.Set(delay)     => delay.map(now + _.toMillis)
      }
      copy(wakes = next.fold(wakes - at)(wakes.updated(at, _)))
    }
  }
}
