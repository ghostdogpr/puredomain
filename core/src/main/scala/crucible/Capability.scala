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
  *   def charge(order: OrderId, customer: Customer): Payment
  * }
  * object Payments extends Capability[Payments]
  * }}}
  * In a policy whose header names `Payments`, `Payments.charge(order, customer)` calls the implementation that the
  * runtime was given.
  */
trait Capability[T]

object Capability {

  // An implicit def, since a given Conversion would make the compiler warn at each call in user code.
  implicit inline def forward[T](@unused capability: Capability[T]): T = ${ Macros.capability[T] }
}
