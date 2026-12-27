package puredomain.runtime.internal

import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit.NANOSECONDS

import scala.concurrent.duration.FiniteDuration

// Runs the background work of a runtime until it is closed: its steps on one virtual thread, and what must not
// wait for them on others, such as each handling of a policy.
final private[runtime] class Background {
  import Background.*

  @volatile private var running = true
  private var threads           = Set.empty[Thread]
  // Has a permit for each handling that ended since the last step started. A step can't use one up by accident while it
  // waits for something else, as it could with `unpark`.
  private val ends              = new Semaphore(0)

  // Runs `step` until `close`, each time after the delay that the previous one returned, or sooner if a handling ends.
  def start(step: () => FiniteDuration): Unit = repeat("puredomain-runtime", ends)(step)

  // It checks `running` before it waits, since a store can swallow the interruption of `close`. Any other interruption,
  // such as one that a view leaves, only ends the wait.
  def repeat(name: String, wakes: Semaphore = new Semaphore(0))(step: () => FiniteDuration): Unit = fork(name) { () =>
    while (running)
      try {
        wakes.drainPermits(): Unit
        val delay = step()
        if (running) wakes.tryAcquire(delay.toNanos, NANOSECONDS): Unit
      } catch { case _: InterruptedException => () }
  }

  // Wakes the steps at the end, since the next event of the same instance may wait for this one.
  def startApart(handling: () => Unit): Unit = fork("puredomain-task") { () =>
    try handling()
    finally ends.release()
  }

  def isRunning: Boolean = running

  def fork(name: String)(work: () => Unit): Unit = synchronized {
    if (running) {
      val thread = Thread.ofVirtual().name(name).start { () =>
        try work()
        finally synchronized(threads -= Thread.currentThread())
      }
      threads += thread
    }
  }

  // Waits for the threads to end, then runs `last` on another one, even if the caller is interrupted meanwhile. A
  // handling that closes its own runtime does neither, since the others may wait for it. It is stopped at its next call
  // or send.
  def close(last: () => Unit): Unit = {
    val current = Thread.currentThread()
    val all     = synchronized {
      running = false
      threads
    }
    (all - current).foreach(_.interrupt())
    if (!all.contains(current)) {
      var isInterrupted              = false
      def join(thread: Thread): Unit =
        while (thread.isAlive)
          try thread.join()
          catch { case _: InterruptedException => isInterrupted = true }
      all.foreach(join)
      join(Thread.startVirtualThread(() => last()))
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

  // Work that fails because the runtime is closing isn't logged.
  def log(message: => String, error: Throwable): Unit = if (running) logger.log(System.Logger.Level.ERROR, message, error)
}

private object Background {
  private lazy val logger = System.getLogger("puredomain.runtime")
}
