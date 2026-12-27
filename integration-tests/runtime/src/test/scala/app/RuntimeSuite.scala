package app

import java.util.concurrent.{CyclicBarrier, FutureTask}
import java.util.concurrent.TimeUnit.{NANOSECONDS, SECONDS}
import java.util.concurrent.atomic.AtomicBoolean

import scala.annotation.tailrec
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Using

abstract class RuntimeSuite extends munit.FunSuite with Stores {
  protected val longLease: FiniteDuration = 1.minute

  protected def useRuntimes[R <: AutoCloseable, A](runtimes: R*)(body: => A): A = Using.Manager { use =>
    runtimes.foreach(use(_))
    body
  }.get

  // Waits until `actual` is `expected`. It looks again after the writes to a store and the takes from it, since a
  // runtime always does one of these after its work. A test that must fail when some work waits for the end of a lease
  // needs a longer lease than `within`, such as `longLease`.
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

  protected def start[A](run: => A): (thread: Thread, result: FutureTask[A]) = {
    val result = new FutureTask(() => run)
    (Thread.startVirtualThread(result), result)
  }

  // Waits until `thread` waits without a time limit, as a command does for its turn.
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
      store.before = { case WatchedStore.Call.Write if isFirst.getAndSet(false) => barrier.await(10, SECONDS): Unit }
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
