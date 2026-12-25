package puredomain.runtime.internal

import scala.concurrent.duration.FiniteDuration
import scala.util.Try

import puredomain.runtime.Store
import puredomain.runtime.Store.Claim

// Renews the leases of the tasks that run on their own threads, so that no other runtime takes them.
final private[runtime] class Leases(store: Store, background: Background, lease: FiniteDuration) {
  private val period  = lease.toNanos / 3
  private var renewal = System.nanoTime() + period
  // Whether the store failed at the last renewal.
  private var isLate  = false

  // Renews the leases each time that a third of their duration has passed, and sooner after a failure. Returns whether
  // they are all renewed.
  def renew(): Boolean = {
    val now = System.nanoTime()
    if (now - renewal >= 0) {
      val failures = background.claims.flatMap(renewOne)
      if (!isLate)
        failures.headOption.foreach(
          background.log("The lease of a policy's handling or a rebuild can't be renewed. No other one starts until it is.", _)
        )
      isLate = failures.nonEmpty
      renewal = now + (if (isLate) period / 10 else period)
    }
    !isLate
  }

  private def renewOne(claim: Claim): Option[Throwable] = {
    val failure = Try(store.write(Task.renewal(claim, lease))).failed.toOption
    // The store may have swallowed the interruption of `close`.
    background.proceed()
    failure
  }
}
