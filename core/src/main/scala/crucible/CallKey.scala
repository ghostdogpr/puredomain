package crucible

import scala.language.experimental.safe

/**
  * Identifies one call that a policy makes to a capability. The methods of a capability take it as their last
  * parameter:
  * {{{
  * trait Payments {
  *   def charge(order: OrderId, customer: Customer)(using CallKey): Payment
  * }
  * }}}
  * A runtime can handle an event again after a failure or a restart. Each call then has the same `key` as before,
  * provided that the policy makes the same calls and sends in the same order. Pass the key to the provider as an
  * idempotency key, so that the provider does the work once and returns the original result.
  *
  * A method that the cases of a policy share returns a `Handling`, such as `Handling[Payment]`, instead of taking a
  * `CallKey`. Otherwise all its calls would have the same key.
  *
  * A test can create a key, as in `CallKey("k-1")`.
  */
final class CallKey(val key: String)

object CallKey {

  // Each call takes a new key from the job.
  given next: (job: Policy.Job) => CallKey = job.call()
}
