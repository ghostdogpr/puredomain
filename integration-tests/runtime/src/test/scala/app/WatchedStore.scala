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
// wait. It has the formats of its last runtime. `activity` gets a permit after each write and each take.
class WatchedStore(open: () => Store, activity: Semaphore) extends Store {
  import WatchedStore.{isOfSnapshot, Call}

  private var shared = open()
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

  // How many entries of streams it has read.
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
  def endHour(): Unit = wake(waits)

  // Ends the leases of this node, so that any node can take its keys, as when this one has crashed or is late. A test
  // calls it once, since a second call would also end the leases that others got on the same keys meanwhile.
  def endLeases(): Unit = wake(leases.keySet)

  private def wake(keys: java.util.Set[Key]): Unit =
    shared.write(keys.asScala.map(_ -> Change(wake = Some(Wake.Postpone(Duration.Zero)))).toMap): Unit

  // How many of the outcomes that this node saved, or found already saved, still exist.
  def outcomes: Int = shared.get(keysOfWrites.flatten.filter(_.name.startsWith("[\"receipt\"")).toSet).size

  // The values and the entries that the keys of its writes still have.
  def texts: List[String] = {
    val keys = keysOfWrites.flatten.toSet
    shared.get(keys).values.flatMap(_.text).toList ++ keys.toList.flatMap(shared.read(_, 0L, Int.MaxValue)).map(_.text)
  }

  def withFormats(formats: Formats[?, ?]): Store = {
    shared = shared.withFormats(formats)
    this
  }

  def get(keys: Set[Key]): Map[Key, Value] = reach(callOn(keys, Call.Get)) {
    beforeGet(keys)
    shared.get(keys)
  }

  def read(stream: Key, after: Long, limit: Int): Vector[Entry] = reach(Call.Read) {
    val entries = shared.read(stream, after, limit)
    length.addAndGet(entries.size): Unit
    entries
  }

  def list(name: String, group: Option[String], isReversed: Boolean, after: Option[String], limit: Int): Vector[Line] =
    reach(Call.List)(shared.list(name, group, isReversed, after, limit))

  def write(changes: Map[Key, Change], remove: Set[String]): Boolean =
    try {
      writes.add(changes.keySet): Unit
      val call = callOf(changes)
      reach(callOn(changes.keySet, call)) {
        val isDone = shared.write(changes, remove)
        if (isDone)
          changes.foreach {
            case (key, Change(wake = Some(Wake.Set(delay))))                                => leave(key, delay)
            case (key, Change(wake = Some(Wake.Postpone(delay)))) if !isRenewal(key, delay) => leave(key, Some(delay))
            case _                                                                          => ()
          }
        isDone
      }
    } finally activity.release()

  def take(names: Set[String], lease: FiniteDuration, limit: Int): Vector[Claim] =
    try
      reach(Call.Take) {
        val claims = shared.take(names, lease, limit)
        claims.foreach(claim => leases.put(claim.key, lease): Unit)
        count.addAndGet(claims.size): Unit
        claims
      }
    finally activity.release()

  def ids(name: String): Vector[String] = reach(Call.List)(shared.ids(name))

  def lag(names: Set[String]): FiniteDuration = reach(Call.Lag)(shared.lag(names))

  private def leave(key: Key, delay: Option[FiniteDuration]): Unit = {
    leases.remove(key): Unit
    if (delay.contains(1.hour)) waits.add(key): Unit
  }

  private def callOn(keys: Set[Key], call: Call): Call =
    if (call != Call.Renew && keys.forall(key => WatchedStore.ofRebuilds.exists(key.name.startsWith))) Call.Rebuild else call

  // Whether a write that postpones `key` by `delay` keeps the task for a new lease.
  private def isRenewal(key: Key, delay: FiniteDuration): Boolean = Option(leases.get(key)).contains(delay)

  // A write that ends a turn puts the progress and sets the wake time, or postpones it for a retry. A retry without a
  // delay counts as a plain `Write`, since it can't be told apart from a release.
  private def callOf(changes: Map[Key, Change]): Call = {
    val all      = changes.values
    val isFinish = changes.exists {
      case (_, Change(put = Some(_), wake = Some(Wake.Set(_))))            => true
      case (key, Change(put = Some(_), wake = Some(Wake.Postpone(delay)))) => delay > Duration.Zero && !isRenewal(key, delay)
      case _                                                               => false
    }
    if (changes.keySet.forall(isOfSnapshot)) Call.Snapshot
    else if (all.forall { case Change(put = None, append = Vector(), wake = Some(Wake.Postpone(_))) => true; case _ => false }) Call.Renew
    else if (!isFinish) Call.Write
    else Call.Finish(all.flatMap(_.trim).maxOption.getOrElse(0L))
  }
}

object WatchedStore {
  // How the names of the keys of rebuilds start.
  private val ofRebuilds = List("[\"task\",\"rebuild\"", "[\"additions\"")

  def isOfSnapshot(key: Key): Boolean = key.name.startsWith("[\"snapshot\"")

  enum Call {
    case Get, Read, List, Take, Lag, Write

    // An operation that only concerns a rebuild, besides a `Renew`.
    case Rebuild

    // A write that only postpones a task, to renew its lease or to give it back.
    case Renew

    // A write that saves a snapshot.
    case Snapshot

    // The write that ends a turn, unless it is a retry without a delay. `last` is the position of the last entry that it
    // removes, or 0 if it removes none.
    case Finish(last: Long)
  }

  val down: PartialFunction[Call, Unit] = { case _ => throw new IOException("connection refused") }
}
