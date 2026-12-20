package app

import scala.annotation.tailrec
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.Duration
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
    * Waits for what runtimes do in the background.
    */
  @tailrec final protected def eventually[A](actual: => A, expected: A, attempts: Int = 500)(using munit.Location): Unit =
    if (attempts == 0 || actual == expected) assertEquals(actual, expected)
    else {
      Thread.sleep(10)
      eventually(actual, expected, attempts - 1)
    }

  /**
    * Runs `tasks` at the same time, and returns their results.
    */
  protected def runTogether[A](tasks: Seq[() => A]): Seq[A] = {
    // Each on its own thread. Native has no virtual ones.
    val threads = ExecutionContext.fromExecutor(task => new Thread(task).start())
    val results = tasks.map(task => Future(task())(using threads))
    // All of them end before a failure does the test, which then closes what they use.
    results.foreach(Await.ready(_, Duration.Inf))
    results.map(Await.result(_, Duration.Inf))
  }
}
