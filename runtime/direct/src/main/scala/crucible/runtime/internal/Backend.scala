package crucible.runtime.internal

import kyo.compat.*

/**
  * What this backend runs, which the macros check where a runtime is created, and how a policy's send waits for its outcome.
  */
private[runtime] object Backend {
  val runsPolicies = true

  val await: Jobs.Await = [A] => (io: CIO[A]) => io.lower
}
