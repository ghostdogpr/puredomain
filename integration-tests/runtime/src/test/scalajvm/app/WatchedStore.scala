package app

import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import crucible.runtime.*
import crucible.runtime.Store.*

/**
  * One node's connection to a store that it shares with others, which `open` opens. A test counts its calls, shortens its
  * leases and makes it fail or wait.
  */
class WatchedStore[V](open: () => Store { type Stored = V }) extends Store {
  import WatchedStore.Call

  type Stored    = V
  type Format[A] = Text[A, V]

  private val shared = open()
  private val made   = new ConcurrentLinkedQueue[Call]

  /**
    * The connection of another node to the same store.
    */
  def node(): WatchedStore[V] = new WatchedStore(open)

  def calls(which: PartialFunction[Call, Any]): Int = made.asScala.count(which.isDefinedAt)

  // What happens before an operation, or instead of it when it throws or doesn't return. What it throws is a failure of the
  // store, as a store reports it.
  @volatile var lease: Option[FiniteDuration]       = None
  @volatile var before: PartialFunction[Call, Unit] = PartialFunction.empty

  /**
    * Makes the next write fail, even one that finishes a job, as when its runtime crashes before it, and sets `crashed`.
    */
  def crashBeforeNextWrite(crashed: AtomicBoolean): Unit =
    before = { case Call.Write | Call.Finish(_) if crashed.compareAndSet(false, true) => throw new IOException("crash") }

  private def reach[A](call: Call)(run: => A): A = {
    made.add(call): Unit
    try before.applyOrElse(call, _ => ())
    catch { case NonFatal(error) => throw StoreFailure(error) }
    run
  }

  def records: Store.Format[Record[V], V] = shared.records

  def get(partition: Partition[V], keys: Set[Key[V]]): Map[Key[V], Versioned[V]] = reach(Call.Get)(shared.get(partition, keys))
  def read(partition: Partition[V], stream: Key[V], after: Long): Vector[V]      = reach(Call.Read)(shared.read(partition, stream, after))
  def list(key: Key[V]): Map[Partition[V], Versioned[V]]                         = reach(Call.List)(shared.list(key))
  def write(partition: Partition[V], batch: Batch[V]): Boolean                   =
    reach(batch.finish match {
      case Some(Finish.Remove(_, done)) if done > 0 => Call.Finish(done)
      case Some(Finish.Replace(_, _, _))            => Call.Finish(0)
      case _                                        => Call.Write
    })(shared.write(partition, batch))

  def take(queues: List[String], lease: FiniteDuration, limit: Int): Option[Claim[V]] =
    reach(Call.Take)(shared.take(queues, this.lease.getOrElse(lease), limit))
}

object WatchedStore {
  enum Call {
    case Get, Read, Take, List, Write

    /**
      * The write of what a runtime did in the background, and not the one that releases what it took. `done` is the number
      * of entries that it removes, none when it replaces the first one.
      */
    case Finish(done: Int)
  }

  /**
    * Makes every operation fail.
    */
  val down: PartialFunction[Call, Unit] = { case _ => throw new IOException("connection refused") }
}
