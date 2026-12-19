package crucible.runtime.internal

import scala.concurrent.duration.FiniteDuration
import scala.util.Try

import crucible.runtime.Store
import crucible.runtime.Store.Claim

/**
  * The leases of the handlings that run apart from the background's steps. The steps renew them, so that no runtime takes their tasks.
  */
final private[runtime] class Leases(store: Store, background: Background, lease: FiniteDuration) {
  private val period  = lease.toNanos / 3
  private var renewal = System.nanoTime() + period
  // Whether the store failed for one at the last renewal.
  private var isLate  = false

  /**
    * Renews each lease when a third of its time has passed, or sooner after the store failed for one, and returns whether none is
    * late.
    */
  def renew(): Boolean = {
    val now = System.nanoTime()
    if (now - renewal >= 0) {
      val failures = background.claims.flatMap(renew)
      if (!isLate)
        failures.headOption.foreach(background.log("The lease of a policy's handling can't be renewed. No other handling starts until it is.", _))
      isLate = failures.nonEmpty
      renewal = now + (if (isLate) period / 10 else period)
    }
    !isLate
  }

  private def renew(claim: Claim): Option[Throwable] = {
    val failure = Try(store.write(claim.partition, Task.renewal(claim, lease))).failed.toOption
    // The store may have swallowed the interruption of `close`.
    background.proceed()
    failure
  }
}
