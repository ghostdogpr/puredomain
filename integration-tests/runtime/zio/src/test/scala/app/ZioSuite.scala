package app

import java.util.concurrent.TimeoutException

import zio.{durationInt, Cause, Exit, IO, Schedule, UIO, Unsafe, ZIO}

abstract class ZioSuite extends munit.FunSuite with InMemory {

  /**
    * Runs `effect`, as an application's main fiber does, and fails the test with its cause.
    */
  protected def run[A](effect: IO[Any, A]): A = {
    val exit = Unsafe.unsafe { unsafe ?=>
      zio.Runtime.default.unsafe.run(effect.disconnect.timeoutFailCause(Cause.die(new TimeoutException))(10.seconds))
    }
    exit match {
      case Exit.Success(a)     => a
      case Exit.Failure(cause) => fail(cause.prettyPrint)
    }
  }

  /**
    * Waits for what runtimes do in the background.
    */
  protected def eventually[A](actual: => A, expected: A)(using munit.Location): UIO[Unit] =
    ZIO
      .succeed(actual)
      .repeat(Schedule.recurUntil[A](_ == expected) && Schedule.spaced(10.millis) && Schedule.recurs(800))
      .map(_ => assertEquals(actual, expected))
}
