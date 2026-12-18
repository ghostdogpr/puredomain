package crucible.runtime.internal

import kyo.compat.*

/**
  * Work that a runtime does in the background until `stop` is released.
  */
final private[runtime] class Background(stop: CLatch) {

  /**
    * Repeats `step` until `stop` is released, which interrupts the current one. It is a loop, since recursive `flatMap`s would
    * keep a thread waiting every 256 steps. It also checks `stop`, since a store can swallow an interruption.
    */
  def repeat(step: CIO[Unit]): CIO[Unit] = CIO.race(CIO.defer(while (isRunning) step.lower), stop.await)

  /**
    * Runs `work`, and `failed` with anything it throws, even a fatal error, which would end the loop without a trace. What
    * an interruption by `stop` throws isn't a failure.
    */
  def attempt(work: CIO[Unit])(failed: Throwable => CIO[Unit]): CIO[Unit] = CIO.defer {
    try work.lower
    catch { case e: Throwable if isRunning => failed(e).lower }
  }

  private def isRunning: Boolean = stop.lower.getCount > 0
}
