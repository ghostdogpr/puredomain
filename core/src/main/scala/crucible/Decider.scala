package crucible

import scala.language.experimental.safe

import purelogic.{Abort, StateReader}

/**
  * An [[Aggregate]] or a [[StateMachine]], which a model lists and a runtime runs. It decides the commands of each
  * instance, identified by an `Id`, and keeps the instance's `State`. Each command comes with a `Context`.
  */
trait Decider extends caps.Pure {
  type Id
  type State
  type Context

  /**
    * What deciding a command can do: read and set the state, reject the command with an `E`, and read the context and
    * the id.
    */
  type Decide[E, A] = (purelogic.State[State], Abort[E], Call[Context, Id]) ?=> A

  /**
    * What answering a query can do: read the state, reject the query with an `E`, and read the context and the id.
    */
  type Read[E, A] = (StateReader[State], Abort[E], Call[Context, Id]) ?=> A

  /**
    * A business rule: a check that reads the state, the context and the id, and rejects with an `E`. Commands, queries,
    * transitions and other rules call it. It is a method, with or without the values it checks:
    * {{{
    * private def mustBeCustomer: Rule[NotYourOrder] = ensure(get.customer.forall(_ == context), NotYourOrder(id))
    * }}}
    * A rule can call the rules whose rejections are among its own. Scala gives an enum's case the type of the enum, so
    * a rule that rejects with one case names the case's type, as in `ensure[NoParcels.type](parcels > 0, NoParcels)`.
    */
  type Rule[E] = Read[E, Unit]

  /**
    * A query of this aggregate or state machine. It is rejected with an `E` or replies an `A`.
    */
  type Query[+E, +A] = crucible.Query[this.type, E, A]

  /**
    * The state of a new instance.
    */
  def initial: State

  /**
    * The query that `body` answers on the instance whose id is `id`. Each query is a method that calls `query`, so
    * callers can only ask the queries that the aggregate declares:
    * {{{
    * def canWithdraw(account: Id, amount: Int): Query[Closed, Boolean] = query(account) {
    *   ensure(get.open, Closed)
    *   get.balance >= amount
    * }
    * }}}
    * The body runs when a runtime asks the query, so it can't keep a capability such as a state reader. It reads the
    * method's arguments, and the state, context and id that the runtime gives it.
    */
  final protected def query[E, A](id: Id)(body: (StateReader[State], Abort[E], Call[Context, Id]) ?-> A): Query[E, A] = {
    val at = id
    new crucible.Query[this.type, E, A] {
      val aggregate: Decider.this.type = Decider.this
      val id: aggregate.Id             = at
      def read: aggregate.Read[E, A]   = body
    }
  }

  /**
    * The context of the command or query being decided or answered.
    */
  final def context(using call: Call[Context, Id]): Context = call.context

  /**
    * The id of the instance that decides the command or answers the query.
    */
  final def id(using call: Call[Context, Id]): Id = call.id
}
