package crucible

import scala.language.experimental.safe

/**
  * The call of a capability by a policy, which a capability's methods take as their last parameter:
  * {{{
  * trait Payments {
  *   def charge(order: OrderId, customer: Customer)(using CallContext): Payment
  * }
  * }}}
  * When a policy's handling of an event runs again, each call has the same `key`, which an implementation passes to its
  * provider as an idempotency key. A test makes one with its own key, as in `CallContext("k-1")`.
  */
final class CallContext(val key: String)

object CallContext {

  /**
    * The context of the next call of the policy that handles an event.
    */
  given next: (job: Policy.Job) => CallContext = job.call()
}
