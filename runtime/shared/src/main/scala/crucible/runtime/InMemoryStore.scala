package crucible.runtime

import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec
import scala.concurrent.duration.FiniteDuration

import kyo.compat.*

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

  def get(keys: Set[Key[Any]]): CIO[Map[Key[Any], Versioned[Any]]] = CIO.defer {
    val values = data.get.values
    keys.flatMap(key => values.get(key).map(key -> _)).toMap
  }

  def read(stream: Key[Any], after: Long): CIO[Vector[Any]] = CIO.defer {
    val entries = data.get.stream(stream)
    entries.drop(after.min(entries.size).toInt)
  }

  def write(batch: Batch[Any]): CIO[Result[Any]] = update { data =>
    val Batch(values, streams, queues) = batch
    def isStale                        = queues.finish.exists(f => !data.line(f.claim.queue, f.claim.id).token.contains(f.claim.token))
    def isConflict                     =
      values.expect.exists((k, v) => data.version(k) != v) || streams.expect.exists((k, v) => data.stream(k).size != v) || isStale
    values.insert.flatMap(one => data.values.get(one.key)) match {
      case Some(first)        => (data, Result.Exists(first.value))
      case None if isConflict => (data, Result.Conflict)
      case None               =>
        val written  = (values.put ++ values.insert).map((key, value) => key -> Versioned(data.version(key) + 1, value))
        val appended = streams.append.map((key, entries) => key -> (data.stream(key) ++ entries))
        val finished = queues.finish.foldLeft(data)((data, f) => data.updateLine(f.claim.queue, f.claim.id)(_.finish(f.done, data.now)))
        val added    = queues.add.foldLeft(finished)((data, a) => data.updateLine(a.queue, a.id)(_.add(a.values, data.now + a.after.toMillis.max(0L))))
        (added.copy(values = data.values ++ written, streams = data.streams ++ appended), Result.Done)
    }
  }

  def take(queues: List[String], lease: FiniteDuration, limit: Int): CIO[Option[Claim[Any]]] = update { data =>
    val ready = data.lines.iterator.filter { case ((queue, _), line) => queues.contains(queue) && line.readyAt.exists(_ <= data.now) }
    ready.minByOption(_._2.readyAt) match {
      case Some(((queue, id), line)) =>
        val token = data.next
        val taken = line.entries.iterator.takeWhile(_.due <= data.now).take(limit).map(_.value).toVector
        val held  = data.updateLine(queue, id)(_.copy(token = Some(token), free = data.now + lease.toMillis))
        (held.copy(next = token + 1), Some(Claim(token, queue, id, taken)))
      case None                      => (data, None)
    }
  }

  private def update[A](change: Data => (Data, A)): CIO[A] = CIO.defer {
    @tailrec def swap(): A = {
      val before     = data.get
      // The clock of the computer can go back, and the order of the entries relies on this one.
      val (after, a) = change(before.copy(now = before.now.max(System.currentTimeMillis())))
      if (data.compareAndSet(before, after)) a else swap()
    }
    swap()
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
    values: Map[Key[Any], Versioned[Any]],
    streams: Map[Key[Any], Vector[Any]],
    // By queue and id. A line without entries isn't kept.
    lines: Map[(String, Any), Line],
    // The next token.
    next: Long,
    now: Long
  ) {
    def stream(key: Key[Any]): Vector[Any] = streams.getOrElse(key, Vector.empty)
    def version(key: Key[Any]): Long       = values.get(key).fold(0L)(_.version)
    def line(queue: String, id: Any): Line = lines.getOrElse((queue, id), Line(Vector.empty, None, 0L))

    def updateLine(queue: String, id: Any)(change: Line => Line): Data = {
      val line = change(this.line(queue, id))
      copy(lines = if (line.entries.isEmpty) lines - ((queue, id)) else lines.updated((queue, id), line))
    }
  }

  final private case class Entry(due: Long, value: Any)

  // `entries` are in the order in which they are due. `token` is that of the last take, until it is finished, and nothing can
  // be taken before `free`.
  final private case class Line(entries: Vector[Entry], token: Option[Long], free: Long) {
    def readyAt: Option[Long] = entries.headOption.map(_.due.max(free))

    def finish(done: Int, now: Long): Line = Line(entries.drop(done), None, now)

    def add(values: Vector[Any], due: Long): Line = {
      val added           = values.map(Entry(due, _))
      val (before, after) = if (entries.lastOption.forall(_.due <= due)) (entries, Vector.empty) else entries.span(_.due <= due)
      copy(entries = before ++ added ++ after)
    }
  }
}
