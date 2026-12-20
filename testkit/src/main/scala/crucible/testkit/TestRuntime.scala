package crucible.testkit

import java.time.Instant

import scala.annotation.{tailrec, unused}

import crucible.{Decider, Duration, Model, Query, Request, Subscriber, View}
import crucible.runtime.{DeadLetter, Formats, IdReuse, InMemoryStore, Store}
import crucible.runtime.internal.Engine

/**
  * Runs a model in memory, for tests. Each call returns once the views and the policies have handled the events that it led to:
  * {{{
  * val runtime = TestRuntime(Bank)
  * runtime.send(Account(alice, Deposit(10)))  // Right(10)
  * runtime.query(Account.balance(alice))      // Right(10)
  * runtime.state(Account, alice)              // Account.State(10, open = true)
  * }}}
  * Its policies call the capabilities it is given, usually fakes. The events of a command that a fake sends are handled once the
  * fake has returned. When a policy fails, the failure is logged, and the policy is tried again as its `retries` say, then its
  * event becomes a dead letter. Only `advance` moves the time, so the retries and the scheduled commands wait for it.
  *
  * A command that breaks an invariant isn't saved, and fails the call that runs it with an `AssertionError` that names the
  * rule, whether a test, a policy or a schedule sent it. An assertion that fails in a fake, unless the policy catches it, and
  * what a view or a scheduled command throws, fail the call too, and are tried again once `advance` has moved the time by 30
  * seconds.
  */
final class TestRuntime[M <: Model[?, ?]] private (open: (Store, () -> Long) -> Engine.ForModel[M]) {
  // The time, and the one that the runtime goes to, in milliseconds since 1970.
  private var time      = 0L
  private var end       = 0L
  private var isRunning = false
  private val store     = new InMemoryStore(() => time)
  private val engine    = open(store, () => time)

  /**
    * The current time, which commands and queries read as `now`. It starts at 1970-01-01T00:00:00Z, and only `advance` moves it.
    */
  def now: Instant = Instant.ofEpochMilli(time)

  /**
    * Moves the time by `duration`, from one scheduled command or retry to the next, so that each runs at its own time, and
    * what it schedules before the end runs too. A negative duration is none.
    */
  def advance(duration: Duration): Unit = {
    end += duration.millis.max(0L)
    settle(())
  }

  /**
    * The events that the policies failed to handle.
    */
  def deadLetters: List[DeadLetter] = engine.deadLetters

  /**
    * Has the policy of `letter` handle its event again, with a new budget of retries and the same keys. It returns `false` if
    * the letter was replayed or dropped already.
    */
  def replay(letter: DeadLetter): Boolean = settle(engine.replay(letter))

  /**
    * Removes `letter`, and returns `false` if it was replayed or dropped already.
    */
  def drop(letter: DeadLetter): Boolean = engine.drop(letter)

  // Does what is due until `end`, then returns `outcome`. A capability that calls the runtime while a policy handles an event
  // leaves this to the call that runs the policy.
  private def settle[A](outcome: A): A = {
    if (!isRunning) {
      isRunning = true
      try runToEnd()
      finally {
        isRunning = false
        // The time stays where a failure stopped it.
        end = time
      }
    }
    outcome
  }

  @tailrec private def runToEnd(): Unit = {
    engine.runNext()
    val next = store.nextWake.filter(_ <= end)
    // What is ready now may be due since earlier, and the time doesn't go back.
    time = next.fold(end)(_.max(time))
    if (next.nonEmpty) runToEnd()
  }
}

object TestRuntime {

  /**
    * A runtime for `model`, in which no instance has accepted a command yet, and whose policies call `capabilities`, each
    * found by the trait it extends, the first one if several do. As for a runtime, the [[crucible.runtime.Json]] codec of
    * each type of the model is derived, unless a `JsonValueCodec` is given here. It fails, naming each problem, when the
    * model can't run with them.
    */
  def apply[G <: Decider, W <: Subscriber](model: Model[G, W], capabilities: Any*)(
    using formats: Formats[G, W]
  ): TestRuntime[model.type] =
    new TestRuntime[model.type]((store, clock) => new Engine(model, store, formats, capabilities, clock, isTest = true))

  extension [G <: Decider, W <: Subscriber](runtime: TestRuntime[? <: Model[G, W]]) {

    /**
      * Sends `request` with `context`, and returns its rejection or its reply once nothing is due. The views and the policies have
      * then handled the events it emitted, unless a policy waits to try an earlier event of the same instance again.
      */
    def send[D <: Decider, E, A, C](request: Request[D, E, A], context: C)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, C]
    ): Either[E, A] =
      runtime.settle(runtime.engine.send(request, reads.context(context)))

    /**
      * Sends `request` as above, once: sending it again to the same instance with the same `id` and the same context has the
      * same outcome, without applying it again. With another command or another context, it is rejected with an
      * [[crucible.runtime.IdReuse]].
      */
    def send[D <: Decider, E, A, C](request: Request[D, E, A], context: C, id: String)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, C]
    ): Either[E | IdReuse, A] =
      runtime.settle(runtime.engine.send(request, reads.context(context), id))

    /**
      * Sends `request` to an aggregate or a state machine that reads no context.
      */
    def send[D <: Decider, E, A](request: Request[D, E, A])(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, Unit]
    ): Either[E, A] =
      runtime.send(request, ())

    /**
      * Sends `request` once with the id `id`, to an aggregate or a state machine that reads no context.
      */
    def send[D <: Decider { type Context = Unit }, E, A](request: Request[D, E, A], id: String)(
      using @unused listed: Model.Lists[G, D]
    ): Either[E | IdReuse, A] =
      runtime.send(request, (), id)

    /**
      * Asks `query` with `context`, returning its rejection or its reply.
      */
    def query[D <: Decider, E, A, C](query: Query[D, E, A], context: C)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[query.aggregate.Context, C]
    ): Either[E, A] =
      runtime.engine.query(query, reads.context(context))

    /**
      * Asks `query` as above, to an aggregate or a state machine that reads no context.
      */
    def query[D <: Decider, E, A](query: Query[D, E, A])(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[query.aggregate.Context, Unit]
    ): Either[E, A] =
      runtime.query(query, ())

    /**
      * The value of a key of a view, as in `read(Sales(tea))`. It is the view's initial value until an event changes it.
      */
    def read[V <: View[?, ?]](entry: View.Entry[V])(using @unused listed: Model.Lists[W, V]): entry.view.Value = runtime.engine.read(entry)

    /**
      * Decides `request` with `context` as `send` does, without checking the invariants or keeping the state it leaves:
      * the state before, the rejection or the reply, the state after and the events emitted. The runtime is unchanged.
      */
    def inspect[D <: Decider, E, A, C](request: Request[D, E, A], context: C)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, C]
    ): Inspection[request.aggregate.State, E, A, request.aggregate.Event] = {
      val target   = runtime.engine.instancesOf(request.aggregate)
      val before   = target.state(request.id)
      val decision = request.aggregate.run(before, target.callOf(reads.context(context), request.id))(request.decide)
      Inspection(before, decision.outcome, decision.after, decision.events)
    }

    /**
      * Inspects `request` as above, for an aggregate or a state machine that reads no context.
      */
    def inspect[D <: Decider, E, A](request: Request[D, E, A])(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, Unit]
    ): Inspection[request.aggregate.State, E, A, request.aggregate.Event] =
      runtime.inspect(request, ())

    /**
      * The current state of the instance of `aggregate` whose id is `id`. It is the aggregate's initial state until the
      * instance accepts a command.
      */
    def state[D <: Decider](aggregate: D, id: aggregate.Id)(using @unused listed: Model.Lists[G, D]): aggregate.State =
      runtime.engine.instancesOf(aggregate).state(id)
  }
}
