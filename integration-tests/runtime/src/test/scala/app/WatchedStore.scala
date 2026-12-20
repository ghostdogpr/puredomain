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
  private val waits = new ConcurrentLinkedQueue[Key]

  /**
    * Ends each delay of an hour that was given here, so that a test doesn't wait for it.
    */
  def endHour(): Unit = shared.write(waits.asScala.map(_ -> Change(wake = Some(Wake.Set(Some(Duration.Zero))))).toMap): Unit

  def get(keys: Set[Key]): Map[Key, Value]                           = reach(callOn(keys, Call.Get))(shared.get(keys))
  def read(stream: Key, after: Long, limit: Int): Vector[Entry]      = reach(callOn(Set(stream), Call.Read))(shared.read(stream, after, limit))
  def write(changes: Map[Key, Change]): Boolean                      = {
    val isDone = reach(callOn(changes.keySet, callOf(changes)))(shared.write(changes))
    if (isDone) changes.foreach((key, change) => if (change.wake.contains(Wake.Set(Some(1.hour)))) waits.add(key): Unit)
    isDone
  }
  def take(names: Set[String], lease: FiniteDuration): Option[Claim] = reach(Call.Take)(shared.take(names, lease))

  private def callOn(keys: Set[Key], call: Call): Call =
    if (keys.forall(key => WatchedStore.ofRebuilds.exists(key.name.startsWith))) Call.Directory else call

  // What a runtime did sets the wake time of a key with its progress, and only what releases it does so at once without an entry less.
  private def callOf(changes: Map[Key, Change]): Call = {
    val all      = changes.values
    val trims    = changes.collect { case (stream, Change(trim = Some(position))) => stream -> position }
    val isFinish = all.exists {
      case Change(put = Some(_), wake = Some(Wake.Set(delay))) => trims.nonEmpty || !delay.contains(Duration.Zero)
      case _                                                   => false
    }
    if (all.forall { case Change(put = None, append = Vector(), wake = Some(Wake.Set(_))) => true; case _ => false }) Call.Renew
    else if (!isFinish) Call.Write
    else Call.Finish(trims.map((stream, position) => shared.read(stream, 0, Int.MaxValue).count(_.position <= position)).sum)
  }
}

object WatchedStore {
  // How the names of the keys of the directories and of the rebuilds start.
  private val ofRebuilds = List("[\"instances\"", "[\"rebuild\"", "[\"task\",\"rebuild\"")

  enum Call {
    case Get, Read, Take, Write

    /**
      * An operation that only concerns the rebuilds of the views of an event-sourced aggregate, or the list of its instances.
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
