package puredomain.runtime.internal

import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit.NANOSECONDS

import scala.concurrent.duration.*
import scala.jdk.DurationConverters.*

final private[runtime] class Background {
  import Background.*

  @volatile private var running = true
  private var threads           = Map.empty[Thread, Option[Semaphore]]
  // A semaphore keeps wakeups separate from unrelated uses of LockSupport on this thread.
  private val ends              = new Semaphore(0)

  def start(step: () => FiniteDuration): Unit = repeat("puredomain-runtime", Some(ends))(step)

  // The store may have swallowed the shutdown interrupt. Check before waiting again.
  def repeat(name: String, ends: Option[Semaphore] = None)(step: () => FiniteDuration): Unit = fork(name, ends) { () =>
    val wakes = ends.getOrElse(new Semaphore(0))
    while (running)
      try {
        wakes.drainPermits(): Unit
        val delay = step()
        if (running) wakes.tryAcquire(delay.toNanos, NANOSECONDS): Unit
      } catch { case _: InterruptedException => () }
  }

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

  // A task closing its own runtime cannot join threads that may be waiting for it. Give an in-flight take time to
  // finish before interrupting it or its leases may go unused until expiry.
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

  // Clear any leftover interrupt before checking running so a concurrent shutdown cannot be missed.
  def proceed(): Unit = {
    Thread.interrupted(): Unit
    if (!running) throw new InterruptedException("The runtime was closed.")
  }

  // Logging can block or throw, so it runs on a separate thread.
  def log(message: => String, error: Throwable): Unit =
    fork("puredomain-log")(() => logger.log(System.Logger.Level.ERROR, message, error))
}

private object Background {
  private val Grace = 3.seconds

  private lazy val logger = System.getLogger("puredomain.runtime")
}
