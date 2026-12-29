package puredomain

import scala.language.experimental.safe

/**
  * A read-only request for one instance of `G`. It returns an `A` or rejects with an `E`.
  */
abstract class Query[+G <: Decider, +E, +A] private[puredomain] (
  val aggregate: G
)(
  val id: aggregate.Id
) {

  private[puredomain] def read: aggregate.Read[E, A]
}
