package puredomain

import scala.language.experimental.safe

/**
  * A read of one instance of `G`, which replies an `A` or is rejected with an `E`. An aggregate declares each of its
  * queries as a method:
  * {{{
  * def balance(account: Id): Query[Nothing, Int] = query(account) {
  *   state.balance
  * }
  * }}}
  */
abstract class Query[+G <: Decider, +E, +A] private[puredomain] (
  val aggregate: G
)(
  val id: aggregate.Id
) {

  private[puredomain] def read: aggregate.Read[E, A]
}
