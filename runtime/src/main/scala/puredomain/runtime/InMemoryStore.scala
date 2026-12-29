package puredomain.runtime

import scala.collection.immutable.{TreeMap, TreeSeqMap}
import scala.concurrent.duration.{DurationLong, FiniteDuration}

import puredomain.runtime.Store.*

// `clock` gives the time in milliseconds.
final private[puredomain] class InMemoryStore(clock: () -> Long) extends Store {
  import InMemoryStore.{*, given}

  @volatile private var data = Data(TreeMap.empty, TreeSeqMap.empty)

  def get(keys: Set[Key]): Map[Key, Row] = {
    val rows = data.rows
    keys.iterator.flatMap(key => rows.get(key).map(key -> _)).toMap
  }

  def list(group: String, after: Option[String], isReversed: Boolean, limit: Int): Vector[(String, Row)] = {
    // All the characters of an id come between these two.
    val (first, last)                     = ("\u0000", "\u007f")
    def rows(from: String, until: String) = data.rows.range(Key(group, from), Key(group, until))
    val page                              =
      if (isReversed) rows(first, after.getOrElse(last)).takeRight(limit).toVector.reverse
      else rows(after.getOrElse("") + first, last).take(limit).toVector
    page.map((key, row) => (key.id, row))
  }

  // Writes and takes run one at a time, since a take that tried again after each write could go on forever.
  def write(expect: Map[Key, Long], put: Map[Key, String], remove: Set[Key], schedule: Map[Key, Schedule]): Boolean = synchronized {
    val isExpected = expect.forall((key, version) => data.rows.get(key).fold(0L)(_.version) == version)
    if (isExpected) {
      val now  = clock()
      val rows = put.foldLeft(data.rows -- remove) {
        case (rows, (key, text)) =>
          rows.updated(key, Row(rows.get(key).fold(1L)(_.version + 1), text))
      }
      data = schedule.foldLeft(Data(rows, data.times -- remove)) {
        case (Data(rows, all), (key, change)) =>
          val times = Times.after(all.getOrElse(key, Times.Never), change, now)
          Data(if (rows.contains(key)) rows else rows.updated(key, Row(1L, "")), if (times == Times.Never) all - key else all.updated(key, times))
      }
    }
    isExpected
  }

  def take(groups: Set[String], lease: FiniteDuration, limit: Int): Vector[(Key, Row)] = synchronized {
    val now    = clock()
    val ready  = data.times.iterator.filter((key, times) => times.ready <= now && groups.contains(key.group)).toVector.sortBy(_._2.ready)
    val claims = ready.take(limit).flatMap((key, times) => data.rows.get(key).map(row => (key, times, row.copy(version = row.version + 1))))
    data = claims.foldLeft(data) {
      case (Data(rows, all), (key, times, row)) =>
        // Reinsert at the end so a row that stays ready cannot starve its peers.
        Data(rows.updated(key, row), (all - key).updated(key, times.copy(held = now + lease.toMillis)))
    }
    claims.map((key, _, row) => (key, row))
  }

  def lag(groups: Set[String]): FiniteDuration = {
    val now = clock()
    data.times.iterator.collect { case (key, times) if groups.contains(key.group) => now - times.due }.foldLeft(0L)(_.max(_)).millis
  }

  def nextTake: Option[Long] = data.times.valuesIterator.map(_.ready).minOption
}

private[puredomain] object InMemoryStore {
  final private case class Times(due: Long, held: Long) {
    def ready: Long = due.max(held)
  }

  private object Times {
    val Never: Times = Times(Long.MaxValue, Long.MinValue)

    def after(current: Times, change: Schedule, now: Long): Times = change match {
      case Schedule.Wake(delay)      => current.copy(due = current.due.min(now + delay.toMillis))
      case Schedule.Set(Some(delay)) =>
        val end = now + delay.toMillis
        // Reset the hold to now so a repeatedly overdue row goes behind other ready rows.
        Times(if (current.due == Never.due) end else current.due.max(end), held = now)
      case Schedule.Set(None)        => Never
      case Schedule.Hold(delay)      => current.copy(held = now + delay.toMillis)
    }
  }

  private given Ordering[Key] = Ordering.by(key => (key.group, key.id))

  // Insertion order makes tests deterministic when several rows become ready together.
  final private case class Data(rows: TreeMap[Key, Row], times: TreeSeqMap[Key, Times])
}
