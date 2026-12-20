package crucible

import scala.language.experimental.safe

/**
  * A command to one instance of the aggregate or state machine `G`. It is rejected with an `E` or replies an `A`. Only
  * `G` builds one, from an id and one of its commands, and a runtime sends it:
  * {{{
  * shop.send(Order(order, CheckOut), ann)
  * }}}
  */
abstract class Request[+G <: Decider, +E, +A] private[crucible] (
  /**
    * The aggregate or state machine that decides the command.
    */
  val aggregate: G
)(
  /**
    * The id of the instance that decides the command.
    */
  val id: aggregate.Id,
  private[crucible] val command: aggregate.AnyCommand
) {

  private[crucible] def decide: aggregate.Decide[E, A]
}
