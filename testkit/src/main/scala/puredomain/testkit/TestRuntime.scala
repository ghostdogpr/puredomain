package puredomain.testkit

import java.time.Instant

import scala.annotation.{tailrec, unused}

import puredomain.{Decider, Duration, Model, Page, Query, Request, Subscriber, View}
import puredomain.internal.{Handler, PageRequest}
import puredomain.runtime.{DeadLetter, Formats, InMemoryStore, Store}
import puredomain.runtime.internal.Engine

/**
  * Runs a model in memory, for tests. `send`, `advance` and `replay` return once the views and the policies have done
  * all the work that is due:
  * {{{
  * val runtime = TestRuntime(Bank)
  * runtime.send(Account(alice, Deposit(10)))  // Right(10)
  * runtime.query(Account.balance(alice))      // Right(10)
  * runtime.state(Account, alice)              // Account.State(10, open = true)
  * }}}
  * Only `advance` moves the time, and the scheduled commands and the retries that are due later wait for it. The
  * policies call the capabilities that the runtime is given, which are usually fakes. When a fake sends a command, the
  * events of this command are handled after the policy returns. A policy that fails is retried as its `retries` say,
  * and the later events of the same instance wait for it. After the last attempt, the event goes to `onFailure`, or
  * becomes a dead letter. The failed attempts aren't logged: the error of the last one is in `deadLetters`.
  *
  * A command that breaks an invariant isn't saved, and the call that led to it fails with an `AssertionError` that
  * names the rule. The call also fails when a view or a scheduled command throws, or when an assertion fails in a fake
  * and the policy doesn't catch it.
  */
final class TestRuntime[M <: Model[?, ?]] private (open: (Store, () -> Long) -> Engine.ForModel[M]) {
  // In milliseconds since 1970. `end` is the time that `advance` goes to.
  private var time      = 0L
  private var end       = 0L
  private var isRunning = false
  private val store     = new InMemoryStore(() => time)
  private val engine    = open(store, () => time)

  /**
    * The current time, which commands and queries read as `now`. It starts at 1970-01-01T00:00:00Z, and only `advance`
    * moves it.
    */
  def now: Instant = Instant.ofEpochMilli(time)

  /**
    * Moves the time forward by `duration`. Each scheduled command and each retry that becomes due runs at its own time.
    */
  def advance(duration: Duration): Unit = {
    end += duration.millis.max(0L)
    settle(())
  }

  /**
    * The events that the policies gave up on.
    */
  def deadLetters: List[DeadLetter] = engine.deadLetters

  /**
    * Gives the event of `letter` to its policy again, with all its retries and the same keys. It returns `false` if the
    * letter was already replayed or dropped.
    */
  def replay(letter: DeadLetter): Boolean = settle(engine.replay(letter))

  /**
    * Removes `letter`. It returns `false` if the letter was already replayed or dropped.
    */
  def drop(letter: DeadLetter): Boolean = engine.drop(letter)

  // Does the work that is due until `end`, then returns `outcome`. When a capability calls the runtime during this
  // work, the outer call does the rest.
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
    val next = store.nextTake(engine.groups).filter(_ <= end)
    // The next wake time can be in the past, and the time doesn't go back.
    time = next.fold(end)(_.max(time))
    if (next.nonEmpty) runToEnd()
  }
}

object TestRuntime {

  /**
    * A runtime for `model`, whose instances are all new. A policy that needs a capability gets the first of
    * `capabilities` that implements it. The codecs of the model are derived as for a [[puredomain.runtime.Runtime]]. It
    * throws an exception that names each problem when the model can't run, such as when a capability is missing.
    */
  def apply[G <: Handler, W <: Subscriber](model: Model[G, W], capabilities: Any*)(
    using formats: Formats[G, W]
  ): TestRuntime[model.type] =
    new TestRuntime[model.type]((store, clock) => new Engine(model, store, formats, capabilities, clock, isTest = true))

  extension [G <: Handler, W <: Subscriber](runtime: TestRuntime[? <: Model[G, W]]) {

    /**
      * Sends `request` with `context`, and returns its reply or its rejection.
      */
    def send[D <: Handler, E, A, C](request: Request[D, E, A], context: C)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, C]
    ): Either[E, A] =
      runtime.settle(runtime.engine.send(request, reads.context(context)))

    /**
      * Sends `request` once. If it is sent again to the same instance with the same `id` and the same context, it isn't
      * applied again and has the same outcome. If the `id` was used for another command or with another context, it
      * throws an [[puredomain.runtime.IdReuse]].
      */
    def send[D <: Handler, E, A, C](request: Request[D, E, A], context: C, id: String)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, C]
    ): Either[E, A] =
      runtime.settle(runtime.engine.send(request, reads.context(context), id))

    /**
      * Sends `request` to an aggregate that reads no context.
      */
    def send[D <: Handler, E, A](request: Request[D, E, A])(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, Unit]
    ): Either[E, A] =
      runtime.send(request, ())

    /**
      * Sends `request` once, to an aggregate that reads no context.
      */
    def send[D <: Handler { type Context = Unit }, E, A](request: Request[D, E, A], id: String)(
      using @unused listed: Model.Lists[G, D]
    ): Either[E, A] =
      runtime.send(request, (), id)

    /**
      * Asks `query` with `context`, and returns its reply or its rejection.
      */
    def query[D <: Decider, E, A, C](query: Query[D, E, A], context: C)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[query.aggregate.Context, C]
    ): Either[E, A] =
      runtime.engine.query(query, reads.context(context))

    /**
      * Asks `query` to an aggregate that reads no context.
      */
    def query[D <: Decider, E, A](query: Query[D, E, A])(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[query.aggregate.Context, Unit]
    ): Either[E, A] =
      runtime.query(query, ())

    /**
      * The value of a key of a view, as in `read(Sales(tea))`.
      */
    def read[V <: View[?, ?]](entry: View.Entry[V])(using @unused listed: Model.Lists[W, V]): entry.view.Value = runtime.engine.read(entry)

    /**
      * A page of the keys of a view, as in `read(Sales.newest(10))`.
      */
    def read[V <: View[?, ?], A](page: PageRequest[V, A])(using @unused listed: Model.Lists[W, V]): Page[A] = runtime.engine.read(page)

    /**
      * Shows what sending `request` with `context` would do, and changes nothing. It doesn't check the invariants.
      */
    def inspect[D <: Decider, E, A, C](request: Request[D, E, A], context: C)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, C]
    ): Inspection[request.aggregate.State, E, A, request.aggregate.Event] = {
      val target   = runtime.engine.instancesOf(request.aggregate)
      val before   = target.state(request.id)
      val decision = request.aggregate.run(before, target.callOf(reads.context(context), request.id))(request.decision.decide)
      Inspection(before, decision.outcome, decision.after, decision.events)
    }

    /**
      * Inspects `request` for an aggregate that reads no context.
      */
    def inspect[D <: Decider, E, A](request: Request[D, E, A])(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, Unit]
    ): Inspection[request.aggregate.State, E, A, request.aggregate.Event] =
      runtime.inspect(request, ())

    /**
      * The current state of the instance `id` of `aggregate`.
      */
    def state[D <: Decider](aggregate: D, id: aggregate.Id)(using @unused listed: Model.Lists[G, D]): aggregate.State =
      runtime.engine.instancesOf(aggregate).state(id)

    /**
      * Deletes the data of the instance `id` of `aggregate` and the work that it still has. The views keep their values,
      * and the instance starts from `initial` again.
      */
    def delete[D <: Decider](aggregate: D, id: aggregate.Id)(using @unused listed: Model.Lists[G, D]): Unit =
      runtime.settle(runtime.engine.instancesOf(aggregate).delete(id))
  }
}
