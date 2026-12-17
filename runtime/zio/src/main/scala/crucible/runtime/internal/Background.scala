package crucible.runtime.internal

import kyo.compat.*

/**
  * Work that a runtime does in the background until `stop` is released.
  */
final private[runtime] class Background(stop: CLatch) {

  /**
    * Repeats `step` until `stop` is released, which interrupts the current one. It is interruptible even though the runtime is
    * acquired, and so starts it, in a region that isn't.
    */
  def repeat(step: CIO[Unit]): CIO[Unit] = CIO.race(CIO.lift(step.lower.forever.interruptible), stop.await)

  /**
    * Runs `work`, and `failed` with any failure, even a defect, which would end the loop without a trace.
    */
  def attempt(work: CIO[Unit])(failed: Throwable => CIO[Unit]): CIO[Unit] =
    CIO.lift(work.lower.catchAllCause(cause => failed(cause.squash).lower))
}
