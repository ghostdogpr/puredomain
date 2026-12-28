package puredomain.runtime.internal

import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit.NANOSECONDS

import scala.concurrent.duration.*
import scala.jdk.DurationConverters.*

// Runs the background work of a runtime until it is closed: its steps on one virtual thread, and each task on
// its own one.
final private[runtime] class Background {
  import Background.*

  @volatile private var running = true
  // The one that takes the tasks has `ends`, which wakes it.
  private var threads           = Map.empty[Thread, Option[Semaphore]]
  // Has a permit for each task that ended since the last step started. A step can't use one up by accident while it waits
  // for something else, as it could with `unpark`.
  private val ends              = new Semaphore(0)

  // Runs `step` until `close`, each time after the delay that the previous one returned, or sooner if a task ends.
  def start(step: () => FiniteDuration): Unit = repeat("puredomain-runtime", Some(ends))(step)

  // It checks `running` before it waits, since a store can swallow the interruption of `close`, and so that it never misses
  // its permit. Any other interruption only ends the wait.
  def repeat(name: String, ends: Option[Semaphore] = None)(step: () => FiniteDuration): Unit = fork(name, ends) { () =>
    val wakes = ends.getOrElse(new Semaphore(0))
    while (running)
      try {
        wakes.drainPermits(): Unit
        val delay = step()
        if (running) wakes.tryAcquire(delay.toNanos, NANOSECONDS): Unit
      } catch { case _: InterruptedException => () }
  }

  // Wakes the steps at the end, since other work may wait for the place of this task.
  def startTask(task: () => Unit): Unit = fork("puredomain-task") { () =>
    try task()
    finally ends.release()
  }

  def isRunning: Boolean = running

  def fork(name: String, wakes: Option[Semaphore] = None)(work: () => Unit): Unit = synchronized {
    if (running) {
      val thread = Thread.ofVirtual().name(name).start { () =>
        try work()
        finally synchronized(threads -= Thread.currentThread())
      }
      threads += thread -> wakes
    }
  }

  // Waits for the threads to end, then runs `last` on another one, even if the caller is interrupted meanwhile. A
  // handling that closes its own runtime does neither, since the others may wait for it. It is stopped at its next call
  // or send.
  //
  // The thread that takes the tasks has some time to end before it is interrupted. A store can go on with a `take` after an
  // interruption, and nobody would then have the tasks until their leases end.
  def close(last: () => Unit): Unit = {
    val current = Thread.currentThread()
    val all     = synchronized {
      running = false
      threads
    }
    (all - current).foreach((thread, wakes) => wakes.fold(thread.interrupt())(_.release()))
    if (!all.contains(current)) {
      val end           = Thread.startVirtualThread { () =>
        all.foreach((thread, wakes) => if (wakes.nonEmpty && !thread.join(Grace.toJava)) thread.interrupt())
        all.keys.foreach(_.join())
        last()
      }
      var isInterrupted = false
      while (end.isAlive)
        try end.join()
        catch { case _: InterruptedException => isInterrupted = true }
      if (isInterrupted) current.interrupt()
    }
  }

  // Clears an interruption that user code or a store may have left on this thread, and throws if the runtime is
  // closing. It clears it before it checks `running`, so that a thread that clears the interruption of `close` stops
  // all the same.
  def proceed(): Unit = {
    Thread.interrupted(): Unit
    if (!running) throw new InterruptedException("The runtime was closed.")
  }

  // On its own thread, since a logger can block or throw. Work that fails because the runtime is closing isn't logged.
  def log(message: => String, error: Throwable): Unit =
    fork("puredomain-log")(() => logger.log(System.Logger.Level.ERROR, message, error))
}

private object Background {
  // How long a `take` has to end once the runtime is closed.
  private val Grace = 3.seconds

  private lazy val logger = System.getLogger("puredomain.runtime")
}
