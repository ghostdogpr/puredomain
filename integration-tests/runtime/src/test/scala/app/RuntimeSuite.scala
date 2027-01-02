package app

import java.io.IOException
import java.util.concurrent.{CountDownLatch, CyclicBarrier, FutureTask}
import java.util.concurrent.TimeUnit.{NANOSECONDS, SECONDS}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}

import scala.annotation.tailrec
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Using

import puredomain.runtime.{RebuildInProgress, Runtime}

abstract class RuntimeSuite extends munit.FunSuite with Stores {
  import WatchedStore.Call

  protected val longLease: FiniteDuration = 1.minute

  // Saves in the same millisecond sort by id hash.
  private val ticks              = new AtomicLong
  protected def nextTick(): Long = ticks.incrementAndGet()

  protected def useRuntimes[R <: AutoCloseable, A](runtimes: R*)(body: => A): A = Using.Manager { use =>
    runtimes.foreach(use(_))
    body
  }.get

  // Every completed task writes or takes work, so either operation can wake the test. Use a lease longer than
  // `within` when expiry would mask a failure.
  protected def eventually[A](actual: => A, expected: A, within: FiniteDuration = 10.seconds)(using munit.Location): Unit = {
    val end                    = System.nanoTime() + within.toNanos
    @tailrec def check(): Unit = {
      activity.drainPermits(): Unit
      val current = actual
      val left    = end - System.nanoTime()
      if (current == expected || left <= 0) assertEquals(current, expected)
      else {
        activity.tryAcquire(left, NANOSECONDS): Unit
        check()
      }
    }
    check()
  }

  protected def filled[A](read: => A): Option[A] =
    try Some(read)
    catch { case RebuildInProgress(_) => None }

  protected def crashAfter(folds: Int, node: WatchedStore)(runtime: => Runtime[?]): Unit = {
    val crashed = new CountDownLatch(1)
    node.before = {
      case Call.Finish(_) if node.calls { case Call.Finish(_) => } > folds =>
        crashed.countDown()
        throw new IOException("crash")
    }
    useRuntimes(runtime)(assert(crashed.await(10, SECONDS)))
    node.endLeases()
  }

  protected def start[A](run: => A): (thread: Thread, result: FutureTask[A]) = {
    val result = new FutureTask(() => run)
    (Thread.startVirtualThread(result), result)
  }

  protected def waitUntilParked(thread: Thread)(using munit.Location): Unit = {
    val end = System.nanoTime() + 10.seconds.toNanos
    while (thread.getState != Thread.State.WAITING) {
      if (System.nanoTime() > end) fail(s"the thread is ${thread.getState}")
      Thread.onSpinWait()
    }
  }

  // Makes each node wait for the others before its next write, so that they decide on the same state.
  protected def meetBeforeNextWrite(stores: List[WatchedStore]): Unit = {
    val barrier = new CyclicBarrier(stores.size)
    stores.foreach { store =>
      val isFirst = new AtomicBoolean(true)
      store.before = { case Call.Write if isFirst.getAndSet(false) => barrier.await(10, SECONDS): Unit }
    }
  }

  protected def runTogether[A](tasks: Seq[() => A]): Seq[A] = {
    val threads = ExecutionContext.fromExecutor(Thread.startVirtualThread(_): Unit)
    val results = tasks.map(task => Future(task())(using threads))
    // A failure only ends the test once all the tasks have ended, since the test then closes what they use.
    results.foreach(Await.ready(_, 1.minute))
    results.map(Await.result(_, Duration.Zero))
  }
}
