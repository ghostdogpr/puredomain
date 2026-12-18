package app

import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import kyo.compat.*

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

  // What happens before an operation, or instead of it. What it throws is thrown by the operation itself, as a store can do
  // by mistake.
  @volatile var lease: Option[FiniteDuration]            = None
  @volatile var before: PartialFunction[Call, CIO[Unit]] = PartialFunction.empty

  /**
    * Makes the next write fail, even one that finishes a job, as when its runtime crashes before it, and sets `crashed`.
    */
  def crashBeforeNextWrite(crashed: AtomicBoolean): Unit =
    before = { case Call.Write | Call.Finish(_) if crashed.compareAndSet(false, true) => CIO.fail(new IOException("crash")) }

  private def reach[A](call: Call)(run: CIO[A]): CIO[A] = {
    made.add(call): Unit
    before.applyOrElse(call, _ => CIO.unit).flatMap(_ => run)
  }

  def records: Store.Format[Record[V], V] = shared.records

  def get(keys: Set[Key[V]]): CIO[Map[Key[V], Versioned[V]]] = reach(Call.Get)(shared.get(keys))
  def read(stream: Key[V], after: Long): CIO[Vector[V]]      = reach(Call.Read)(shared.read(stream, after))
  def write(batch: Batch[V]): CIO[Result[V]]                 =
    reach(batch.queues.finish match {
      case Some(Finish.Remove(_, done)) if done > 0 => Call.Finish(done)
      case Some(Finish.Replace(_, _, _))            => Call.Finish(0)
      case _                                        => Call.Write
    })(shared.write(batch))

  def take(queues: List[String], lease: FiniteDuration, limit: Int): CIO[Option[Claim[V]]] =
    reach(Call.Take)(shared.take(queues, this.lease.getOrElse(lease), limit))
}

object WatchedStore {
  enum Call {
    case Get, Read, Take, Write

    /**
      * The write of what a runtime did in the background, and not the one that releases what it took. `done` is the number
      * of entries that it removes, none when it replaces the first one.
      */
    case Finish(done: Int)
  }

  /**
    * Makes every operation fail. `get` throws instead of returning a CIO that fails, as a store can do by mistake.
    */
  val down: PartialFunction[Call, CIO[Unit]] = {
    case Call.Get => refuse()
    case _        => CIO.defer(refuse())
  }

  private def refuse(): Nothing = throw new IOException("connection refused")
}
