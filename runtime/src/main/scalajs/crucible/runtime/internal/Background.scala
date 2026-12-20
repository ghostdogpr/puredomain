package crucible.runtime.internal

import scala.annotation.unused
import scala.concurrent.duration.{Duration, FiniteDuration}
import scala.scalajs.js.timers.{clearTimeout, setTimeout, SetTimeoutHandle}

import crucible.runtime.Store.Claim

/**
  * Where a runtime works until it is closed: its steps in timers of the event loop, and each policy's handling and each rebuild
  * in the step that takes it. The JVM and Native share another one, and none of its methods makes its caller wait.
  */
final private[runtime] class Background {
  private var running = true
  private var timer   = Option.empty[SetTimeoutHandle]

  /**
    * Runs `step` again and again until `close`, each time after the delay that the previous one returned.
    */
  def start(step: () => FiniteDuration): Unit = next(Duration.Zero, step)

  private def next(delay: FiniteDuration, step: () => FiniteDuration): Unit =
    if (running) timer = Some(setTimeout(delay)(next(step(), step)))

  def startApart(@unused claim: Claim)(handling: () => Unit): Unit = handling()

  /**
    * The claims of the handlings that run apart, which is none since each one runs in its step.
    */
  def claims: List[Claim] = Nil

  /**
    * Stops the steps. It returns at once, since a step can only be running when it is the one that closes the runtime.
    */
  def close(): Unit = {
    running = false
    timer.foreach(clearTimeout)
  }

  /**
    * Throws if the runtime is closed, before the runtime does more for a policy.
    */
  def proceed(): Unit = if (!running) throw new InterruptedException("The runtime was closed.")

  /**
    * Logs what fails, unless the runtime is closed, which makes its work fail.
    */
  def log(message: => String, error: Throwable): Unit = if (running) {
    System.err.println(message)
    error.printStackTrace()
  }
}
