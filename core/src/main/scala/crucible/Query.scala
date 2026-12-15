package crucible

import scala.language.experimental.safe

/**
  * A read of one instance of the aggregate or state machine `G`, which can't change it. It is rejected with an `E` or
  * replies an `A`. Only `G` builds one, in a method named after the read, where its type is `Query[E, A]`:
  * {{{
  * def balance(account: Id): Query[Nothing, Int] = query(account) {
  *   state.balance
  * }
  * }}}
  */
abstract class Query[+G <: Decider, +E, +A] private[crucible] (
  /**
    * The aggregate or state machine whose instance answers the query.
    */
  val aggregate: G
)(
  /**
    * The id of the instance that answers the query.
    */
  val id: aggregate.Id
) {

  private[crucible] def read: aggregate.Read[E, A]
}
