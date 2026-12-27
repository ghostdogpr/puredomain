package puredomain

import scala.language.experimental.safe
import scala.language.implicitConversions
import scala.reflect.ClassTag

/**
  * Lets a [[Policy]] call the capability `T` by its name. `T` is a plain trait, whose companion object extends
  * `Capability[T]`:
  * {{{
  * trait Payments {
  *   def charge(order: OrderId, customer: Customer)(using CallKey): Payment
  * }
  * object Payments extends Capability[Payments]
  * }}}
  * A policy that names `Payments` in its header can call `Payments.charge(order, customer)`, which runs the
  * implementation given to the runtime.
  *
  * An implementation returns the outcomes that the policy handles, such as a declined card, as values. When it throws,
  * the runtime tries the event again later, unless the policy catches the exception. The runtime waits for each call,
  * so an implementation must also throw when its provider takes too long. When a method is called again with the same
  * arguments and [[CallKey]], it must return the original result. If its provider can't do this, call it from a policy
  * with `Retries.none`.
  */
trait Capability[T](using tag: ClassTag[T]) extends caps.Pure {
  private[puredomain] def implementationClass: Class[?] = tag.runtimeClass

  private[puredomain] def find(implementations: Seq[Any]): Option[T] = implementations.collectFirst { case tag(found) => found }
}

object Capability {

  // An implicit def, since a given Conversion would make the compiler warn at each call in user code.
  implicit def forward[T](capability: Capability[T])(using names: Policy.Names[capability.type]): T = names.job.implementation(capability)
}
