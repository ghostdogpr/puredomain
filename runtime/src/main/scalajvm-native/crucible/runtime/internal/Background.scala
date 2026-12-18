package crucible.runtime.internal

import scala.concurrent.duration.FiniteDuration

/**
  * Where a runtime works until it is closed, on the JVM and Native: its steps on a thread, and each policy's handling on its
  * own, which `Platform` starts. None of its methods but `close` makes its caller wait.
  */
final private[runtime] class Background {
  @volatile private var running = true
  // The thread of the steps, and that of the last handling. They are started and read by `close` one at a time.
  private var worker            = Option.empty[Thread]
  private var handling          = Option.empty[Thread]

  /**
    * Runs `step` again and again until `close`, each time after the delay that the previous one returned and once the
    * handling that it started has ended.
    */
  def start(step: () => FiniteDuration): Unit = synchronized {
    worker = Some(Platform.thread("crucible-runtime")(() => repeat(step)))
  }

  // It checks `running` before it waits, since a store can swallow the interruption of `close`. Another interruption, such as
  // one that a view keeps, only ends the wait, and the next turn waits again for a handling that still runs.
  private def repeat(step: () => FiniteDuration): Unit =
    while (running)
      try {
        handling.foreach(_.join())
        val delay = step()
        if (running) Thread.sleep(delay.toMillis)
      } catch { case _: InterruptedException => () }

  /**
    * Runs `handling` on its own thread, so that what it does to its thread, such as keeping an interruption, stays there.
    */
  def apart(handling: () => Unit): Unit = synchronized {
    if (running) this.handling = Some(Platform.thread("crucible-policy")(() => handling()))
  }

  /**
    * Interrupts the steps and the handling, and returns once they have ended. A handling that closes the runtime ends later,
    * and is stopped when it calls a capability or sends a command.
    */
  def close(): Unit = {
    val others = synchronized {
      running = false
      (worker.toList ++ handling).filterNot(_ eq Thread.currentThread())
    }
    others.foreach(_.interrupt())
    others.foreach(_.join())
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
  def log(message: => String, error: Throwable): Unit = if (running) Platform.log(message, error)
}
