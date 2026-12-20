package app

import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import crucible.runtime.*
import crucible.runtime.Store.*

/**
  * One node's connection to a store that it shares with others, which `open` opens. A test counts its calls, and makes it fail
  * or wait.
  */
class WatchedStore(open: () => Store) extends Store {
  import WatchedStore.Call

  private val shared = open()
  private val made   = new ConcurrentLinkedQueue[Call]
  // How many calls haven't ended.
  private val active = new AtomicInteger

  /**
    * The connection of another node to the same store.
    */
  def node(): WatchedStore = new WatchedStore(open)

  def calls(which: PartialFunction[Call, Any]): Int = made.asScala.count(which.isDefinedAt)

  /**
    * Whether each call that was made has ended.
    */
  def isIdle: Boolean = active.get == 0

  // What happens before an operation, or instead of it when it throws or doesn't return. What it throws is a failure of the
  // store, as a store reports it.
  @volatile var before: PartialFunction[Call, Unit] = PartialFunction.empty

  /**
    * Makes the next write that finishes a job fail, as when its runtime crashes before it, and sets `crashed`.
    */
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

  // The keys that were given a delay of an hour.
  private val waits = new ConcurrentLinkedQueue[(Partition, Key)]

  /**
    * Ends each delay of an hour that was given here, so that a test doesn't wait for it.
    */
  def endHour(): Unit =
    waits.asScala.foreach((partition, key) => shared.write(partition, Map(key -> Change(wake = Some(Wake.Set(Some(Duration.Zero)))))): Unit)

  def get(partition: Partition, keys: Set[Key]): Map[Key, Value]                      = reach(callOn(partition, Call.Get))(shared.get(partition, keys))
  def read(partition: Partition, stream: Key, after: Long, limit: Int): Vector[Entry] =
    reach(callOn(partition, Call.Read))(shared.read(partition, stream, after, limit))
  def write(partition: Partition, changes: Map[Key, Change]): Boolean                 = {
    val isDone = reach(callOn(partition, callOf(partition, changes)))(shared.write(partition, changes))
    if (isDone) changes.foreach((key, change) => if (change.wake.contains(Wake.Set(Some(1.hour)))) waits.add((partition, key)): Unit)
    isDone
  }
  def take(keys: Set[Key], lease: FiniteDuration): Option[Claim]                      = reach(Call.Take)(shared.take(keys, lease))

  private def callOn(partition: Partition, call: Call): Call = if (partition.name == "instances") Call.Directory else call

  // What a runtime did sets the wake time of a key with its progress, and only what releases it does so at once without an entry less.
  private def callOf(partition: Partition, changes: Map[Key, Change]): Call = {
    val all      = changes.values
    val trims    = changes.collect { case (stream, Change(trim = Some(position))) => stream -> position }
    val isFinish = all.exists {
      case Change(put = Some(_), wake = Some(Wake.Set(delay))) => trims.nonEmpty || !delay.contains(Duration.Zero)
      case _                                                   => false
    }
    if (all.exists(_.wake.nonEmpty) && all.forall(c => c.put.isEmpty && c.append.isEmpty)) Call.Renew
    else if (!isFinish) Call.Write
    else Call.Finish(trims.map((stream, position) => shared.read(partition, stream, 0, Int.MaxValue).count(_.position <= position)).sum)
  }
}

object WatchedStore {
  enum Call {
    case Get, Read, Take, Write

    /**
      * An operation on the directory of an event-sourced aggregate, which lists its instances and has the rebuilds of its views.
      */
    case Directory

    /**
      * The write that moves the end of a lease.
      */
    case Renew

    /**
      * The write of what a runtime did in the background, and not the one that releases what it took. `count` is the number
      * of entries that it removes, none when it tries the first one again later, or when it folds a history.
      */
    case Finish(count: Int)
  }

  /**
    * Makes every operation fail.
    */
  val down: PartialFunction[Call, Unit] = { case _ => throw new IOException("connection refused") }
}
