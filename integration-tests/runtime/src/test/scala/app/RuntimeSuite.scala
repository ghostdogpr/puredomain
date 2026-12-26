package app

import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.NANOSECONDS

import scala.annotation.tailrec
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Using

abstract class RuntimeSuite extends munit.FunSuite with Stores {
  protected def useRuntimes[R <: AutoCloseable, A](runtimes: R*)(body: => A): A = Using.Manager { use =>
    runtimes.foreach(use(_))
    body
  }.get

  // Waits until `actual` is `expected`, by default for less time than a lease lasts. It looks again after the writes to
  // a store and the takes from it, since a runtime always does one of these after its work.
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

  protected def runTogether[A](tasks: Seq[() => A]): Seq[A] = {
    val threads = ExecutionContext.fromExecutor(Thread.startVirtualThread(_): Unit)
    val results = tasks.map(task => Future(task())(using threads))
    // A failure only ends the test once all the tasks have ended, since the test then closes what they use.
    results.foreach(Await.ready(_, 1.minute))
    results.map(Await.result(_, Duration.Zero))
  }
}
