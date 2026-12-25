package puredomain

import scala.compiletime.summonInline
import scala.language.experimental.safe

/**
  * Identifies the work that a policy does for one event. The methods of a capability take it as their last parameter:
  * {{{
  * trait Payments {
  *   def charge(order: OrderId, customer: Customer)(using CallKey): Payment
  * }
  * }}}
  * Its `key` stays the same when a runtime handles the event again. Pass it to the provider as an idempotency key, so that
  * the provider does the work once and returns the original result. A test can create a key, as in `CallKey("k-1")`.
  */
final class CallKey(val key: String) {

  /**
    * This key with `suffix`, for another operation of the same policy.
    */
  def apply(suffix: String): CallKey = new CallKey(s"$key/$suffix")
}

object CallKey {

  // Inline, so that a `send` outside a policy only fails with its own error.
  inline given handling: CallKey = summonInline[Policy.Job[Nothing]].key
}
