package crucible.runtime

import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec
import scala.concurrent.duration.FiniteDuration

import crucible.runtime.Store.*

/**
  * A [[Store]] that keeps the values themselves, so it can keep any type.
  */
final class InMemoryStore private[runtime] () extends Store {
  import InMemoryStore.*

  type Stored    = Any
  type Format[A] = AsIs[A]

  private val data = new AtomicReference(Data(Map.empty, Map.empty, Map.empty, 0L, 0L))

  def records: AsIs[Record[Any]] = AsIs.any

  def get(partition: Partition[Any], keys: Set[Key[Any]]): Map[Key[Any], Versioned[Any]] = {
    val values = data.get.values
    keys.flatMap(key => values.get((partition, key)).map(key -> _)).toMap
  }

  def read(partition: Partition[Any], stream: Key[Any], after: Long): Vector[Any] = {
    val entries = data.get.stream(partition, stream)
    entries.drop(after.min(entries.size).toInt)
  }

  def write(partition: Partition[Any], batch: Batch[Any]): Boolean = update { data =>
    val isStale = batch.finish.exists(f => !data.line(partition, f.claim.queue).token.contains(f.claim.token))
    if (isStale || batch.expect.exists((key, version) => data.version(partition, key) != version)) (data, false)
    else {
      val values  = batch.put.map((key, value) => (partition, key) -> Versioned(data.version(partition, key) + 1, value))
      val streams = batch.append.map((key, entries) => (partition, key) -> (data.stream(partition, key) ++ entries))
      val rest    = batch.finish.foldLeft(data)((data, f) => data.updateLine(partition, f.claim.queue)(_.finish(f, data.now)))
      val lines   = batch.add.foldLeft(rest)((data, a) => data.updateLine(partition, a.queue)(_.add(a.values, data.now + a.after.toMillis.max(0L))))
      (lines.copy(values = data.values ++ values, streams = data.streams ++ streams), true)
    }
  }

  def take(queues: List[String], lease: FiniteDuration, limit: Int): Option[Claim[Any]] = update { data =>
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

  def list(key: Key[Any]): Map[Partition[Any], Versioned[Any]] = data.get.values.collect { case ((partition, `key`), value) => partition -> value }

  @tailrec private def update[A](change: Data => (Data, A)): A = {
    val before     = data.get
    // The clock of the computer can go back, and the order of the entries relies on this one.
    val (after, a) = change(before.copy(now = before.now.max(System.currentTimeMillis())))
    if (data.compareAndSet(before, after)) a else update(change)
  }
}

object InMemoryStore {

  /**
    * The format of every type, which keeps its values as they are.
    */
  final class AsIs[A] private[InMemoryStore] () extends Store.Format[A, Any] {
    def encode(value: A): Any  = value
    def decode(stored: Any): A = stored.asInstanceOf[A]
  }

  object AsIs {
    given any: [A] => AsIs[A] = new AsIs[A]
  }

  // Times are in milliseconds.
  final private case class Data(
    values: Map[(Partition[Any], Key[Any]), Versioned[Any]],
    streams: Map[(Partition[Any], Key[Any]), Vector[Any]],
    // By partition and queue. A line without entries isn't kept.
    lines: Map[(Partition[Any], String), Line],
    token: Long,
    now: Long
  ) {
    def stream(partition: Partition[Any], key: Key[Any]): Vector[Any] = streams.getOrElse((partition, key), Vector.empty)
    def version(partition: Partition[Any], key: Key[Any]): Long       =
      values.get((partition, key)).fold(stream(partition, key).size.toLong)(_.version)
    def line(partition: Partition[Any], queue: String): Line          = lines.getOrElse((partition, queue), Line(Vector.empty, None, 0L))

    def updateLine(partition: Partition[Any], queue: String)(change: Line => Line): Data = {
      val line = change(this.line(partition, queue))
      copy(lines = if (line.entries.isEmpty) lines - ((partition, queue)) else lines.updated((partition, queue), line))
    }
  }

  final private case class Entry(due: Long, value: Any)

  // `entries` are in the order in which they are due. `token` is that of the last take, until it is finished, and nothing can
  // be taken before `free`.
  final private case class Line(entries: Vector[Entry], token: Option[Long], free: Long) {
    def readyAt: Option[Long] = entries.headOption.map(_.due.max(free))

    def finish(how: Finish[Any], now: Long): Line = how match {
      case Finish.Remove(_, done)          => Line(entries.drop(done), None, now)
      case Finish.Replace(_, first, after) => Line(entries.take(1).map(_.copy(value = first)) ++ entries.drop(1), None, now + after.toMillis.max(0L))
    }

    def add(values: Vector[Any], due: Long): Line = {
      val additions       = values.map(Entry(due, _))
      val (before, after) = if (entries.lastOption.forall(_.due <= due)) (entries, Vector.empty) else entries.span(_.due <= due)
      copy(entries = before ++ additions ++ after)
    }
  }
}
