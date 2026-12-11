package crucible

import purelogic.{Abort, StateReader}

/**
  * An aggregate that answers queries, which read its state without changing it. Its nested `Query` type fills the type
  * member of that name, and its method `read` answers each query:
  * {{{
  * object Account extends Aggregate with Queries {
  *   ...
  *   enum Query[+E, +A] extends crucible.Query[E, A] {
  *     case Balance extends Query[Nothing, Int]
  *   }
  *   def read[E, A](query: Query[E, A]): Read[E, A] = query match {
  *     case Query.Balance => get.balance
  *   }
  * }
  * }}}
  * An aggregate without queries doesn't extend it.
  */
@caps.assumeSafe
trait Queries extends Aggregate {
  type Query[+E, +A] <: crucible.Query[E, A]

  /**
    * What answering a query can do: read the state, refuse the query with one of its rejections, and read its context
    * and the instance's id.
    */
  type Read[E, A] = (StateReader[State], Abort[E], Call[Context, Id]) ?=> A

  def read[E, A](query: Query[E, A]): Read[E, A]
}
