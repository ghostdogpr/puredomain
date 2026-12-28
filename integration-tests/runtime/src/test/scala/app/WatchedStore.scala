package app

import java.io.IOException
import java.util.concurrent.{ConcurrentHashMap, ConcurrentLinkedQueue, Semaphore}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import puredomain.runtime.*
import puredomain.runtime.Store.*

// The connection of one node to a store that it shares with others. A test can count its calls, and make them fail or
// wait. `activity` gets a permit after each write and each take.
class WatchedStore(open: () => Store, activity: Semaphore) extends Store {
  import WatchedStore.{isOf, Call}

  private val shared = open()
  private val made   = new ConcurrentLinkedQueue[Call]
  private val active = new AtomicInteger
  private val count  = new AtomicInteger
  private val length = new AtomicInteger

  private val writes = new ConcurrentLinkedQueue[Set[Key]]

  def node(): WatchedStore = new WatchedStore(open, activity)

  def calls(which: PartialFunction[Call, Any]): Int = made.asScala.count(which.isDefinedAt)

  // The keys of each write, whether it was done or not.
  def keysOfWrites: List[Set[Key]] = writes.asScala.toList

  def isIdle: Boolean = active.get == 0

  def claims: Int = count.get

  // How many entries of tasks and of histories it has read.
  def entries: Int = length.get

  // Runs before each operation. An exception that it throws makes the operation fail with a StoreFailure.
  @volatile var before: PartialFunction[Call, Unit] = PartialFunction.empty

  // Runs before each `get`, with its keys.
  @volatile var beforeGet: Set[Key] => Unit = _ => ()

  // Makes the next write that completes a job fail, as when its runtime crashes before it, and sets `crashed`.
  def crashBeforeNextFinish(crashed: AtomicBoolean): Unit =
    before = { case Call.Finish(_) if crashed.compareAndSet(false, true) => throw new IOException("crash") }

  private def reach[A](call: Call)(run: => A): A = {
    active.incrementAndGet(): Unit
    made.add(call): Unit
    try {
      try before.applyOrElse(call, _ => ())
      catch { case NonFatal(error) => throw StoreFailure(error) }
      run
    } finally active.decrementAndGet(): Unit
  }

  // The keys that were given a delay of an hour, and those that were taken and not released since.
  private val waits  = ConcurrentHashMap.newKeySet[Key]
  private val leases = new ConcurrentHashMap[Key, FiniteDuration]

  def isHolding: Boolean = !leases.isEmpty

  // Ends the delays of an hour that this node gave, so that a test doesn't wait for them. A test calls it once, since a
  // second call would also end the delays that others gave to the same keys meanwhile.
  def endHour(): Unit = {
    schedule(waits, Schedule.Wake(Duration.Zero))
    schedule(waits, Schedule.Hold(Duration.Zero))
  }

  // Ends the leases of this node, so that any node can take its keys, as when this one has crashed or is late. A test
  // calls it once, since a second call would also end the leases that others got on the same keys meanwhile.
  def endLeases(): Unit = schedule(leases.keySet, Schedule.Hold(Duration.Zero))

  private def schedule(keys: java.util.Set[Key], change: Schedule): Unit =
    shared.write(schedule = keys.asScala.map(_ -> change).toMap): Unit

  // How many of the outcomes that this node saved, or found already saved, still exist.
  def outcomes: Int = shared.get(keysOfWrites.flatten.filter(isOf(_, "command")).toSet).size

  // The texts that the keys of its writes still have.
  def texts: List[String] = shared.get(keysOfWrites.flatten.toSet).values.map(_.text).toList

  def get(keys: Set[Key]): Map[Key, Row] = reach(callOn(keys, Call.Get)) {
    beforeGet(keys)
    shared.get(keys)
  }

  def list(group: String, after: Option[String], isReversed: Boolean, limit: Int): Vector[(String, Row)] = {
    val isRead = isOf(group, "work", "history")
    reach(if (isRead) Call.Read else Call.List) {
      val rows = shared.list(group, after, isReversed, limit)
      if (isRead) length.addAndGet(rows.size): Unit
      rows
    }
  }

  def write(expect: Map[Key, Long], put: Map[Key, String], remove: Set[Key], schedule: Map[Key, Schedule]): Boolean =
    try {
      val changes = put.keySet ++ remove ++ schedule.keySet
      // What a store can rely on.
      require(expect.forall((key, version) => version > 0 || put.contains(key)), s"$expect has a missing row that isn't put")
      require(remove.intersect(put.keySet ++ schedule.keySet).isEmpty, s"$remove is changed too")
      require((expect.keySet ++ changes).forall(key => WatchedStore.isValid(key.group) && WatchedStore.isValid(key.id)), changes)
      writes.add(changes): Unit
      reach(callOn(changes, callOf(put, remove, schedule))) {
        val isDone = shared.write(expect, put, remove, schedule)
        if (isDone)
          schedule.foreach {
            case (key, Schedule.Set(delay))                            => leave(key, delay)
            case (key, Schedule.Hold(delay)) if !isRenewal(key, delay) => leave(key, Some(delay))
            case _                                                     => ()
          }
        isDone
      }
    } finally activity.release()

  def take(groups: Set[String], lease: FiniteDuration, limit: Int): Vector[(Key, Row)] =
    if (groups.forall(isOf(_, "command"))) reach(Call.Sweep)(shared.take(groups, lease, limit))
    else
      try
        reach(Call.Take) {
          val claims = shared.take(groups, lease, limit)
          claims.foreach((key, _) => leases.put(key, lease): Unit)
          count.addAndGet(claims.size): Unit
          claims
        }
      finally activity.release()

  def lag(groups: Set[String]): FiniteDuration = reach(Call.Lag)(shared.lag(groups))

  private def leave(key: Key, delay: Option[FiniteDuration]): Unit = {
    leases.remove(key): Unit
    if (delay.contains(1.hour)) waits.add(key): Unit
  }

  private def callOn(keys: Set[Key], call: Call): Call =
    if (call != Call.Renew && keys.forall(key => isOf(key.group, "addition") || key.group.startsWith("[\"task\",\"rebuild\""))) Call.Rebuild
    else call

  // Whether a write that holds `key` for `delay` keeps the task for a new lease.
  private def isRenewal(key: Key, delay: FiniteDuration): Boolean = Option(leases.get(key)).contains(delay)

  // A write that ends a turn puts the progress. It also sets when the task is due or holds it for a retry, unless the turn
  // wasn't taken. A retry without a delay counts as a plain `Write`, since it can't be told apart from a release.
  private def callOf(put: Map[Key, String], remove: Set[Key], schedule: Map[Key, Schedule]): Call = {
    val isFinish = put.keySet.filter(isOf(_, "task")).exists { key =>
      schedule.get(key).forall {
        case Schedule.Hold(delay) => delay > Duration.Zero && !isRenewal(key, delay)
        case Schedule.Set(_)      => true
        case Schedule.Wake(_)     => false
      }
    }
    if (put.isEmpty && schedule.isEmpty && remove.forall(isOf(_, "command"))) Call.Sweep
    else if (schedule.isEmpty && put.keySet.forall(isOf(_, "snapshot"))) Call.Snapshot
    else if (put.isEmpty && schedule.values.forall { case Schedule.Hold(_) => true; case _ => false }) Call.Renew
    else if (!isFinish) Call.Write
    else Call.Finish(remove.filter(isOf(_, "work")).map(key => java.lang.Long.parseLong(key.id.take(16), 16)).maxOption.getOrElse(0L))
  }
}

object WatchedStore {

  def isOf(key: Key, kind: String): Boolean = isOf(key.group, kind)

  private def isOf(group: String, kinds: String*): Boolean = kinds.exists(kind => group.startsWith(s"[\"$kind\""))

  private def isValid(text: String): Boolean = text.nonEmpty && text.length <= 500 && text.forall(c => c >= ' ' && c <= '~')

  enum Call {
    case Get, Read, List, Take, Lag, Write

    // An operation that only concerns a rebuild, besides a `Renew`.
    case Rebuild

    // A write that only holds a task, to renew its lease or to give it back.
    case Renew

    // A write that saves a snapshot.
    case Snapshot

    // What removes the outcomes whose time has come.
    case Sweep

    // The write that ends a turn, unless it is a retry without a delay. `last` is the version of the last entry that
    // it removes, or 0 for a retry and for a view that reads histories. The ids of scheduled commands have no version.
    case Finish(last: Long)
  }

  val down: PartialFunction[Call, Unit] = { case _ => throw new IOException("connection refused") }
}
