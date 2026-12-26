package puredomain

import scala.language.experimental.safe

import puredomain.internal.Handler

/**
  * A command for one instance of `G`, or for the transaction `G`, which replies an `A` or is rejected with an `E`. An
  * aggregate builds it from an id and a command, and a runtime sends it:
  * {{{
  * shop.send(Order(order, CheckOut), ann)
  * }}}
  */
final class Request[+G <: Handler, +E, +A] private[puredomain] (
  val aggregate: G
)(
  val id: aggregate.Id,
  private[puredomain] val command: aggregate.AnyCommand,
  private[puredomain] val decision: aggregate.RequestDecision[E, A]
)
