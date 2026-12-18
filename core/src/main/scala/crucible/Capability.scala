package crucible

import scala.annotation.unused
import scala.language.experimental.safe
import scala.language.implicitConversions

import crucible.internal.Macros

/**
  * Lets the cases of a [[Policy]] call the capability `T` by its name. `T` is a plain trait, and its companion object
  * extends `Capability[T]`:
  * {{{
  * trait Payments {
  *   def charge(order: OrderId, customer: Customer)(using CallKey): Payment
  * }
  * object Payments extends Capability[Payments]
  * }}}
  * In a policy whose header names `Payments`, `Payments.charge(order, customer)` calls the implementation that the
  * runtime was given.
  *
  * What an implementation throws reaches the policy, and the runtime retries the handling of the event unless the policy
  * catches it. Since a handling can run again, an implementation returns the original result for a [[CallKey]] that it
  * was given before, as its provider does for an idempotency key. Outcomes that the policy handles, such as a declined
  * payment, are values. Since the runtime waits for each call, an implementation throws when its provider doesn't answer
  * in time.
  */
trait Capability[T]

object Capability {

  // An implicit def, since a given Conversion would make the compiler warn at each call in user code.
  implicit inline def forward[T](@unused capability: Capability[T]): T = ${ Macros.capability[T] }
}
