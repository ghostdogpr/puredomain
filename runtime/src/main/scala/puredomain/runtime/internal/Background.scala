package puredomain.runtime.internal

import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit.NANOSECONDS

import scala.concurrent.duration.FiniteDuration

import puredomain.runtime.Store.Claim

// Runs the background work of a runtime until it is closed: its steps on one virtual thread, and each handling of a
// policy and each rebuild on its own.
final private[runtime] class Background {
  import Background.*

  @volatile private var running = true
  // Each running thread, with the claim of its task if it isn't the thread of the steps.
  private var threads           = Map.empty[Thread, Option[Claim]]
  // Has a permit for each handling that ended since the last step started. A step can't use one up by accident while it
  // waits for something else, as it could with `unpark`.
  private val ends              = new Semaphore(0)

  // Runs `step` until `close`, each time after the delay that the previous one returned, or sooner if a handling ends.
  def start(step: () => FiniteDuration): Unit = run("puredomain-runtime", None)(() => repeat(step))

  // It checks `running` before it waits, since a store can swallow the interruption of `close`. Any other interruption,
  // such as one that a view leaves, only ends the wait.
  private def repeat(step: () => FiniteDuration): Unit =
    while (running)
      try {
        ends.drainPermits(): Unit
        val delay = step()
        if (running) ends.tryAcquire(delay.toNanos, NANOSECONDS): Unit
      } catch { case _: InterruptedException => () }

  def startApart(claim: Claim)(handling: () => Unit): Unit = run("puredomain-task", Some(claim))(handling)

  private def run(name: String, claim: Option[Claim])(work: () => Unit): Unit = synchronized {
    if (running) {
      val thread = Thread.ofVirtual().name(name).start { () =>
        try work()
        finally end(Thread.currentThread())
      }
      threads += thread -> claim
    }
  }

  def renewInstead(claim: Claim): Unit = synchronized {
    threads = threads.updatedWith(Thread.currentThread())(_.map(_ => Some(claim)))
  }

  def claims: List[Claim] = synchronized(threads.values.flatten.toList)

  // Wakes the steps, since the next event of the same instance may wait for this one.
  private def end(thread: Thread): Unit = {
    synchronized(threads -= thread)
    ends.release()
  }

  // Waits for the threads to end, even if the caller is interrupted meanwhile. A handling that closes its own runtime
  // doesn't wait for the others, since they may wait for it. It is stopped at its next call or send.
  def close(): Unit = {
    val current = Thread.currentThread()
    val all     = synchronized {
      running = false
      threads.keySet
    }
    (all - current).foreach(_.interrupt())
    if (!all.contains(current)) {
      var isInterrupted = false
      all.foreach { thread =>
        while (thread.isAlive)
          try thread.join()
          catch { case _: InterruptedException => isInterrupted = true }
      }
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
