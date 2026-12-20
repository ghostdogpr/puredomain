package crucible

import scala.language.experimental.safe

/**
  * The call of a capability by a policy, which a capability's methods take as their last parameter:
  * {{{
  * trait Payments {
  *   def charge(order: OrderId, customer: Customer)(using CallKey): Payment
  * }
  * }}}
  * A runtime can run a policy's handling of an event again from the start, after a failure or a restart. Its calls and
  * its sends get their keys in the order they run, so a call has the same `key` in each run that makes the same calls
  * and sends before it. An implementation passes the key to its provider as an idempotency key, and the provider returns
  * the original result for a key that it has seen. A test makes one with its own key, as in `CallKey("k-1")`.
  *
  * A method that a policy's cases share returns a `Handling`, as in `Handling[Payment]`, so that each call that it makes has
  * its own key. With `using CallKey`, all its calls would have the same one.
  */
final class CallKey(val key: String)

object CallKey {

  /**
    * The key of the next call of the policy that handles an event.
    */
  given next: (job: Policy.Job) => CallKey = job.call()
}
