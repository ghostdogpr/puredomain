package crucible

import scala.language.experimental.safe

/**
  * A command for one instance of `G`, which replies an `A` or is rejected with an `E`. An aggregate builds it from an
  * id and a command, and a runtime sends it:
  * {{{
  * shop.send(Order(order, CheckOut), ann)
  * }}}
  */
abstract class Request[+G <: Decider, +E, +A] private[crucible] (
  val aggregate: G
)(
  val id: aggregate.Id,
  private[crucible] val command: aggregate.AnyCommand
) {

  private[crucible] def decide: aggregate.Decide[E, A]
}
