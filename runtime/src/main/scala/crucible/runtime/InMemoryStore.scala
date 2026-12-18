package crucible.runtime

import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec
import scala.collection.immutable.TreeSeqMap
import scala.concurrent.duration.FiniteDuration

import crucible.runtime.Store.*

/**
  * A store in memory, whose delays and leases end by the milliseconds of `clock`.
  */
final private[crucible] class InMemoryStore(clock: () -> Long) extends Store {
  import InMemoryStore.*

  private val data = new AtomicReference(Data(TreeSeqMap.empty, Map.empty, TreeSeqMap.empty, 0L, 0L))

  def get(partition: Partition, keys: Set[Key]): Map[Key, Versioned] = {
    val values = data.get.values
    keys.flatMap(key => values.get((partition, key)).map(key -> _)).toMap
  }

  def read(partition: Partition, stream: Key, after: Long): Vector[String] = {
    val entries = data.get.stream(partition, stream)
    entries.drop(after.min(entries.size).toInt)
  }

  def write(partition: Partition, batch: Batch): Boolean = update { data =>
    val isStale = batch.finish.exists(f => !data.line(partition, f.claim.queue).token.contains(f.claim.token))
    if (isStale || batch.expect.exists((key, version) => data.version(partition, key) != version)) (data, false)
    else {
      // One at a time, since `++` uses up the positions of a TreeSeqMap, which only `+` renews.
      val values  = batch.put.foldLeft(data.values) {
        case (values, (key, value)) =>
          values + ((partition, key) -> Versioned(data.version(partition, key) + 1, value))
      }
      val streams = batch.append.map((key, entries) => (partition, key) -> (data.stream(partition, key) ++ entries))
      val rest    = batch.finish.foldLeft(data)((data, f) => data.updateLine(partition, f.claim.queue)(_.finish(f, data.now)))
      val lines   = batch.add.foldLeft(rest)((data, a) => data.updateLine(partition, a.queue)(_.add(a.values, data.now + a.after.toMillis)))
      (lines.copy(values = values, streams = data.streams ++ streams), true)
    }
  }

  def take(queues: List[String], lease: FiniteDuration, limit: Int): Option[Claim] = update { data =>
    val candidates = data.lines.iterator.filter { case ((_, queue), line) => queues.contains(queue) && line.readyAt.exists(_ <= data.now) }
    candidates.minByOption(_._2.readyAt) match {
      case Some(((partition, queue), line)) =>
        val token   = data.token + 1
        val entries = line.entries.iterator.takeWhile(_.due <= data.now).take(limit).map(_.value).toVector
        val hold    = data.updateLine(partition, queue)(_.copy(token = Some(token), free = data.now + lease.toMillis))
        (hold.copy(token = token), Some(Claim(token, partition, queue, entries)))
      case None                             => (data, None)
    }
  }

  def list(key: Key): Map[Partition, Versioned] = data.get.values.collect { case ((partition, `key`), value) => partition -> value }

  /**
    * When the next entry can be taken, which is in the past if one can be taken now.
    */
  def nextReadyAt: Option[Long] = data.get.lines.valuesIterator.flatMap(_.readyAt).minOption

  @tailrec private def update[A](change: Data => (Data, A)): A = {
    val before     = data.get
    // A clock can go back, and the order of the entries relies on this one.
    val (after, a) = change(before.copy(now = before.now.max(clock())))
    if (data.compareAndSet(before, after)) a else update(change)
  }
}

private[crucible] object InMemoryStore {

  // Times are in milliseconds.
  final private case class Data(
    // `values` and `lines` are in the order in which they were added, so that a test runs in the same order each time.
    values: TreeSeqMap[(Partition, Key), Versioned],
    streams: Map[(Partition, Key), Vector[String]],
    // By partition and queue. A line without entries isn't kept.
    lines: TreeSeqMap[(Partition, String), Line],
    token: Long,
    now: Long
  ) {
    def stream(partition: Partition, key: Key): Vector[String] = streams.getOrElse((partition, key), Vector.empty)
    def version(partition: Partition, key: Key): Long          =
      values.get((partition, key)).fold(stream(partition, key).size.toLong)(_.version)
    def line(partition: Partition, queue: String): Line        = lines.getOrElse((partition, queue), Line(Vector.empty, None, 0L))

    def updateLine(partition: Partition, queue: String)(change: Line => Line): Data = {
      val line = change(this.line(partition, queue))
      copy(lines = if (line.entries.isEmpty) lines - ((partition, queue)) else lines.updated((partition, queue), line))
    }
  }

  final private case class Entry(due: Long, value: String)

  // `entries` are in the order in which they are due. `token` is that of the last take, until it is finished, and nothing can
  // be taken before `free`.
  final private case class Line(entries: Vector[Entry], token: Option[Long], free: Long) {
    def readyAt: Option[Long] = entries.headOption.map(_.due.max(free))

    def finish(how: Finish, now: Long): Line = how match {
      case Finish.Remove(_, done)          => Line(entries.drop(done), None, now)
      case Finish.Replace(_, first, after) => Line(entries.take(1).map(_.copy(value = first)) ++ entries.drop(1), None, now + after.toMillis)
    }

    def add(values: Vector[String], due: Long): Line = {
      val additions       = values.map(Entry(due, _))
      val (before, after) = if (entries.lastOption.forall(_.due <= due)) (entries, Vector.empty) else entries.span(_.due <= due)
      copy(entries = before ++ additions ++ after)
    }
  }
}
