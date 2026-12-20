package crucible.runtime.internal

import scala.concurrent.duration.FiniteDuration
import scala.util.Try

import crucible.runtime.Store
import crucible.runtime.Store.Claim

/**
  * The leases of the tasks that run apart from the background's steps, and that of a fold. The steps and the folds renew them, so that
  * no runtime takes their tasks.
  */
final private[runtime] class Leases(store: Store, background: Background, lease: FiniteDuration) {
  private val period  = lease.toNanos / 3
  private var renewal = System.nanoTime() + period
  // Whether the store failed for one at the last renewal.
  private var isLate  = false

  /**
    * Renews each lease, and that of the fold that runs, if there is one, when a third of its time has passed, or sooner after the
    * store failed for one. It returns whether none is late.
    */
  def renew(fold: Option[Claim] = None): Boolean = {
    // The store may have swallowed the interruption of `close` before.
    background.proceed()
    val now = System.nanoTime()
    if (now - renewal >= 0) {
      val failures = (fold ++ background.claims).flatMap(renewOne)
      if (!isLate)
        failures.headOption.foreach(
          background
            .log("The lease of a policy's handling, a rebuild or a fold can't be renewed. No other handling or rebuild starts until it is.", _)
        )
      isLate = failures.nonEmpty
      renewal = now + (if (isLate) period / 10 else period)
    }
    !isLate
  }

  /**
    * Renews the leases, with that of `fold`, between two of its writes, or throws if the runtime is closing.
    */
  def renewDuring(fold: Claim): Unit =
    // The steps renew those of the tasks that run apart. One that did it itself would use up the turn of the fold that the steps run.
    if (background.claims.contains(fold)) background.proceed()
    else renew(Some(fold)): Unit

  private def renewOne(claim: Claim): Option[Throwable] = {
    val failure = Try(store.write(claim.partition, Task.renewal(claim, lease))).failed.toOption
    // The store may have swallowed the interruption of `close`.
    background.proceed()
    failure
  }
}
