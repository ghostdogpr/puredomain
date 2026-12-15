package crucible.testkit

import scala.annotation.unused
import scala.collection.mutable

import crucible.{Decider, Model, Query, Request, Step}
import crucible.testkit.internal.Explorer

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
    * command leaves. A command that breaks an invariant or a step invariant of the aggregate throws an `AssertionError`
    * that names it.
    */
  def send[E, A](request: Request[G, E, A], context: C): Either[E, A] = {
    val before  = state(request.aggregate, request.id)
    val decided = request.aggregate.run(before, context, request.id)(request.decide)
    decided.result.foreach { _ =>
      val broken = request.aggregate.broken(Step(before, request.command, decided.after, context))
      if (broken.nonEmpty) {
        val by = Explorer.caller(context).fold("")(c => s" from $c")
        throw new AssertionError(
          s"""${Explorer.name(request.aggregate)} ${request.id} broke ${Explorer.rules(broken)} with ${request.command}$by:
             |  before: $before
             |  after:  ${decided.after}""".stripMargin
        )
      }
      statesOf(request.aggregate)(request.id) = decided.after
    }
    decided.result
  }

  /**
    * Sends `request` as above, in a model whose context is `Unit`.
    */
  def send[E, A](request: Request[G, E, A])(using none: Model.NoContext[C]): Either[E, A] = send(request, none.context)

  /**
    * Asks `query` with `context`, returning its rejection or its reply.
    */
  def query[E, A](query: Query[G, E, A], context: C): Either[E, A] =
    query.aggregate.run(state(query.aggregate, query.id), context, query.id)(query.read).result

  /**
    * Asks `query` as above, in a model whose context is `Unit`.
    */
  def query[E, A](query: Query[G, E, A])(using none: Model.NoContext[C]): Either[E, A] = this.query(query, none.context)

  /**
    * Decides `request` with `context` as `send` does, without checking the invariants or keeping the state it leaves:
    * the state before, the rejection or the reply, and the state after. The runtime is unchanged.
    */
  def inspect[S, E, A](request: Request[G { type State = S }, E, A], context: C): Inspection[S, E, A] = {
    val before  = state(request.aggregate, request.id)
    val decided = request.aggregate.run(before, context, request.id)(request.decide)
    Inspection(before, decided.result, decided.after)
  }

  /**
    * Inspects `request` as above, in a model whose context is `Unit`.
    */
  def inspect[S, E, A](request: Request[G { type State = S }, E, A])(using none: Model.NoContext[C]): Inspection[S, E, A] =
    inspect(request, none.context)

  /**
    * The current state of the instance of `aggregate` whose id is `id`. It is the aggregate's initial state until the
    * instance accepts a command.
    */
  def state(aggregate: G, id: aggregate.Id): aggregate.State =
    statesOf(aggregate).get(id).fold(aggregate.initial)(_.asInstanceOf[aggregate.State])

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
