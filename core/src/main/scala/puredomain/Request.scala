package puredomain

import scala.language.experimental.safe

import puredomain.internal.Handler

/**
  * A command for an aggregate instance or a transaction. Pass it to `send` to get a reply of type `A` or a rejection
  * of type `E`.
  */
final class Request[+G <: Handler, +E, +A] private[puredomain] (
  val aggregate: G
)(
  val id: aggregate.Id,
  private[puredomain] val command: aggregate.AnyCommand,
  private[puredomain] val decision: aggregate.RequestDecision[E, A]
)
