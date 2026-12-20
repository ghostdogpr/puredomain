package crucible.runtime.internal

import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit.NANOSECONDS

import scala.concurrent.duration.FiniteDuration

import crucible.runtime.Store.Claim

/**
  * Where a runtime works until it is closed: its steps on a virtual thread, and each policy's handling and each rebuild on its own.
  */
final private[runtime] class Background {
  import Background.*

  @volatile private var running = true
  // The threads that run: that of the steps, and those of the handlings, each with the claim of its task.
  private var threads           = Map.empty[Thread, Option[Claim]]
  // One for each handling that ended since the last step started. Unlike `unpark`, what a step waits for can't use it up.
  private val ends              = new Semaphore(0)

  /**
    * Runs `step` again and again until `close`, each time after the delay that the previous one returned, or sooner if a handling
    * ended.
    */
  def start(step: () => FiniteDuration): Unit = run("crucible-runtime", None)(() => repeat(step))

  // It checks `running` before it waits, since a store can swallow the interruption of `close`. Another interruption, such as
  // one that a view keeps, only ends the wait.
  private def repeat(step: () => FiniteDuration): Unit =
    while (running)
      try {
        ends.drainPermits(): Unit
        val delay = step()
        if (running) ends.tryAcquire(delay.toNanos, NANOSECONDS): Unit
      } catch { case _: InterruptedException => () }

  /**
    * Starts `handling`, whose task `claim` took, on its own thread, so that the steps go on, and what it does to its thread, such
    * as keeping an interruption, stays there.
    */
  def startApart(claim: Claim)(handling: () => Unit): Unit = run("crucible-task", Some(claim))(handling)

  private def run(name: String, claim: Option[Claim])(work: () => Unit): Unit = synchronized {
    if (running) {
      val thread = Thread.ofVirtual().name(name).start { () =>
        try work()
        finally end(Thread.currentThread())
      }
      threads += thread -> claim
    }
  }

  /**
    * The claims of the handlings that run apart.
    */
  def claims: List[Claim] = synchronized(threads.values.flatten.toList)

  // The next event of its instance may have waited for it.
  private def end(thread: Thread): Unit = {
    synchronized(threads -= thread)
    ends.release()
  }

  /**
    * Interrupts the steps and the handlings, and returns once they have ended, even if its caller is interrupted meanwhile. One of
    * them that closes the runtime doesn't wait for the others, which may wait for it, and is stopped when it calls a capability or
    * sends a command.
    */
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

  /**
    * Clears an interruption that `close` didn't make, before the runtime does more for a policy, or throws if the runtime is
    * closing. It clears first, so that an interruption by `close` after it stays.
    */
  def proceed(): Unit = {
    Thread.interrupted(): Unit
    if (!running) throw new InterruptedException("The runtime was closed.")
  }

  /**
    * Logs what fails, unless the runtime is closing, which makes its work fail.
    */
  def log(message: => String, error: Throwable): Unit = if (running) logger.log(System.Logger.Level.ERROR, message, error)
}

private object Background {
  private lazy val logger = System.getLogger("crucible.runtime")
}
