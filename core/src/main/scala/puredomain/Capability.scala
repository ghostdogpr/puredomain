package puredomain

import scala.language.experimental.safe
import scala.language.implicitConversions
import scala.reflect.ClassTag

/**
  * A [[Policy]] can call a service through its companion object, as in `object Payments extends Capability[Payments]`.
  * The runtime supplies the implementation of `T`.
  *
  * Return business outcomes as values. Set a timeout and throw on failure so the policy can retry. Calls with the
  * same arguments and [[CallKey]] must return the original result. Use `Retries.none` if the provider cannot
  * guarantee this.
  */
trait Capability[T](using tag: ClassTag[T]) extends caps.Pure {
  private[puredomain] def implementationClass: Class[?] = tag.runtimeClass

  private[puredomain] def find(implementations: Seq[Any]): Option[T] = implementations.collectFirst { case tag(found) => found }
}

object Capability {

  // An implicit def, since a given Conversion would make the compiler warn at each call in user code.
  implicit def forward[T](capability: Capability[T])(using names: Policy.Names[capability.type]): T = names.job.implementation(capability)
}
