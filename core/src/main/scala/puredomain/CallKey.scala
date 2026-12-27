package puredomain

import scala.compiletime.summonInline
import scala.language.experimental.safe

/**
  * Identifies the work that a policy does for one event. An implementation of a capability passes its `key`
  * to the provider as an idempotency key, with a suffix if the provider needs a different one for each operation:
  * {{{
  * def refund(payment: String)(using call: CallKey): Unit =
  *   bank.refund(payment, idempotencyKey = call("refund").key)
  * }}}
  * It stays the same when a runtime handles the event again, so that the provider does the work once and returns the
  * original result. A test can create a key, as in `CallKey("k-1")`.
  */
final class CallKey(val key: String) {

  /**
    * This key with `suffix`, for another operation.
    */
  def apply(suffix: String): CallKey = new CallKey(s"$key/$suffix")
}

object CallKey {

  // Inline, so that a call outside a policy fails with the error of `Policy.Job`.
  inline given handling: CallKey = summonInline[Policy.Job[Nothing]].key
}
