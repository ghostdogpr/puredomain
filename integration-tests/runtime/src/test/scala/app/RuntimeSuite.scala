package app

import java.util.concurrent.TimeUnit.NANOSECONDS

import scala.annotation.tailrec
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Using

abstract class RuntimeSuite extends munit.FunSuite with Stores {

  /**
    * Runs `body` with `runtimes`, as the nodes of one application, and closes them after it.
    */
  protected def useRuntimes[R <: AutoCloseable, A](runtimes: R*)(body: => A): A = Using.Manager { use =>
    runtimes.foreach(use(_))
    body
  }.get

  /**
    * Waits for what runtimes do in the background, for less than the time of their leases. It looks again after each write and each
    * take of a store: what they do changes it, or comes before they look for more to do.
    */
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

  /**
    * Runs `tasks` at the same time, and returns their results.
    */
  protected def runTogether[A](tasks: Seq[() => A]): Seq[A] = {
    val threads = ExecutionContext.fromExecutor(Thread.startVirtualThread(_): Unit)
    val results = tasks.map(task => Future(task())(using threads))
    // All of them end before a failure does the test, which then closes what they use.
    results.foreach(Await.ready(_, 1.minute))
    results.map(Await.result(_, Duration.Zero))
  }
}
