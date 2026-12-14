package crucible.testkit

import scala.annotation.unused
import scala.collection.mutable

import purelogic.{Abort, State}

import crucible.{Call, Decider, Model, Query, Request}

/**
  * Runs a model in memory, for tests. Each command is decided as it is sent, and each instance's state is kept until the
  * runtime is dropped. Commands and queries take a context of type `C` and reach the aggregates and state machines `G`
  * that the model lists.
  * {{{
  * val runtime = TestRuntime(Bank)
  * runtime.send(Account(alice, Deposit(10)))  // Right(10)
  * runtime.query(Account.balance(alice))      // Right(10)
  * runtime.state(Account, alice)              // Account.State(10)
  * }}}
  */
final class TestRuntime[C, G <: Model.Member[C]] private () {
  // Aggregates are found by reference, since an object may override equals. The states found are then the aggregate's
  // own, but the compiler can't tell.
  private var states = List.empty[(Decider, mutable.HashMap[Any, Any])]

  /**
    * Sends `request` with `context`. A rejection leaves the state unchanged, and a reply keeps the state that the
    * command leaves.
    */
  def send[E, A](request: Request[G, E, A], context: C): Either[E, A] =
    run(request.aggregate, request.id, context)(request.decide).map { (next, reply) =>
      statesOf(request.aggregate)(request.id) = next
      reply
    }

  /**
    * Sends `request` as above, in a model whose context is `Unit`.
    */
  def send[E, A](request: Request[G, E, A])(using none: Model.NoContext[C]): Either[E, A] = send(request, none.context)

  /**
    * Asks `query` with `context`, returning its rejection or its reply.
    */
  def query[E, A](query: Query[G, E, A], context: C): Either[E, A] =
    run(query.aggregate, query.id, context)(query.read).map(_._2)

  /**
    * Asks `query` as above, in a model whose context is `Unit`.
    */
  def query[E, A](query: Query[G, E, A])(using none: Model.NoContext[C]): Either[E, A] = this.query(query, none.context)

  /**
    * The current state of the instance of `aggregate` whose id is `id`. It is the aggregate's initial state until the
    * instance accepts a command.
    */
  def state(aggregate: G, id: aggregate.Id): aggregate.State =
    statesOf(aggregate).get(id).fold(aggregate.initial)(_.asInstanceOf[aggregate.State])

  private def run[E, A](aggregate: G, id: aggregate.Id, context: C)(body: aggregate.Decide[E, A]): Either[E, (aggregate.State, A)] =
    Abort[E, (aggregate.State, A)] { (abort: Abort[E]) ?=>
      State[aggregate.State, A](state(aggregate, id)) { (state: State[aggregate.State]) ?=>
        body(using state, abort, new Call(context, id))
      }
    }

  private def statesOf(aggregate: Decider): mutable.HashMap[Any, Any] =
    states.collectFirst { case (listed, instances) if listed eq aggregate => instances }.getOrElse {
      val instances = mutable.HashMap.empty[Any, Any]
      states = (aggregate, instances) :: states
      instances
    }
}

object TestRuntime {

  /**
    * A runtime for `model`, in which no instance has accepted a command yet.
    */
  def apply[C, G <: Model.Member[C]](@unused model: Model[C, G]): TestRuntime[C, G] = new TestRuntime[C, G]
}
