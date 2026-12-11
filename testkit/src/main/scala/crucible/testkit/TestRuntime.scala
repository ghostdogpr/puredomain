package crucible.testkit

import scala.collection.mutable

import purelogic.{Abort, State}

import crucible.{Aggregate, Call, Model, Queries}

/**
  * Runs a model in memory, for tests: each command is decided as it is sent, and each instance's state is kept until the
  * runtime is dropped.
  * {{{
  * val runtime = TestRuntime(Bank)
  * runtime.send(Account, AccountId("alice"), Account.Command.Deposit(10)) // Right(10)
  * runtime.query(Account, AccountId("alice"), Account.Query.Balance)      // Right(10)
  * }}}
  */
final class TestRuntime[C] private (entries: List[Model.Entry[C]]) {
  // The state of each instance that has accepted a command, by its id, for each aggregate that the model lists.
  private val states = entries.map(entry => (entry.aggregate, mutable.HashMap.empty[Any, Any]))

  /**
    * Sends `command` to the instance of `aggregate` whose id is `id`, with `context`. The instance decides it from its
    * current state, or from the aggregate's initial state if it has accepted no command yet. It returns the command's
    * rejection, which leaves the state unchanged, or its reply, keeping the state the command leaves. It throws an
    * `IllegalArgumentException` if the model doesn't list `aggregate`.
    */
  def send[E, A](aggregate: Aggregate, id: aggregate.Id, command: aggregate.Command[E, A], context: C): Either[E, A] = {
    val instances = statesOf(aggregate)
    run(instances, aggregate, id, context)(aggregate.handle(command)).map { (next, reply) =>
      instances(id) = next
      reply
    }
  }

  /**
    * Sends `command` as above, in a model that doesn't declare its context or declares a type of which `()` is a value.
    */
  def send[E, A](aggregate: Aggregate, id: aggregate.Id, command: aggregate.Command[E, A])(using none: Model.NoContext[C]): Either[E, A] =
    send(aggregate, id, command, none.context)

  /**
    * Asks `query` of the instance of `aggregate` whose id is `id`, with `context`, returning its rejection or its reply.
    */
  def query[E, A](aggregate: Queries, id: aggregate.Id, query: aggregate.Query[E, A], context: C): Either[E, A] =
    run(statesOf(aggregate), aggregate, id, context)(aggregate.read(query)).map(_._2)

  /**
    * Asks `query` as above, in a model that doesn't declare its context or declares a type of which `()` is a value.
    */
  def query[E, A](aggregate: Queries, id: aggregate.Id, query: aggregate.Query[E, A])(using none: Model.NoContext[C]): Either[E, A] =
    this.query(aggregate, id, query, none.context)

  // Decides `body` on the instance's current state, returning its rejection, or the state it leaves and its reply.
  // `instances` are those of `aggregate`, and the model's macro checked that it reads contexts of type `C`, but the
  // compiler can't tell.
  private def run[E, A](instances: mutable.HashMap[Any, Any], aggregate: Aggregate, id: aggregate.Id, context: C)(
    body: aggregate.Decide[E, A]
  ): Either[E, (aggregate.State, A)] = {
    val current = instances.get(id).fold(aggregate.initial)(_.asInstanceOf[aggregate.State])
    Abort[E, (aggregate.State, A)] { (abort: Abort[E]) ?=>
      State[aggregate.State, A](current) { (state: State[aggregate.State]) ?=>
        body(using state, abort, new Call(context.asInstanceOf[aggregate.Context], id))
      }
    }
  }

  // Aggregates are found by reference, since an object may override equals.
  private def statesOf(aggregate: Aggregate): mutable.HashMap[Any, Any] =
    states.collectFirst { case (listed, instances) if listed eq aggregate => instances }.getOrElse {
      throw new IllegalArgumentException(s"The model doesn't list ${aggregate.getClass.getName.stripSuffix("$")}.")
    }
}

object TestRuntime {

  /**
    * A runtime for `model`, in which no instance has accepted a command yet.
    */
  def apply(model: Model): TestRuntime[model.Context] = new TestRuntime(model.aggregates)
}
