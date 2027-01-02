package puredomain.testkit

import java.time.Instant

import scala.annotation.{tailrec, unused}

import puredomain.{Decider, Duration, Model, Page, Query, Request, StateKeeper, Subscriber, View}
import puredomain.internal.{Handler, PageRequest, StateListing, ViewListing}
import puredomain.runtime.{DeadLetter, Formats, InMemoryStore, Store}
import puredomain.runtime.internal.Engine

/**
  * Runs a model in memory with a clock controlled by `advance`. Calls to `send`, `advance` and `replay` finish all
  * work due before returning. If a capability sends a command, the policy finishes before the runtime handles that
  * command's events.
  *
  * A broken invariant prevents the command from being saved and raises an `AssertionError`. View and scheduled
  * command errors also reach the caller. Policies follow their retry settings.
  */
final class TestRuntime[M <: Model[?, ?]] private (open: (Store, () -> Long) -> Engine[?, ?]) {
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
    * Retries the event with its original keys and a full set of attempts. Returns `false` if the letter is gone.
    */
  def replay(letter: DeadLetter): Boolean = settle(engine.replay(letter))

  /**
    * Discards the dead letter. Returns `false` if it was already replayed or dropped.
    */
  def drop(letter: DeadLetter): Boolean = engine.drop(letter)

  // A capability can call back into the runtime. Leave pending work to the outermost call.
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
    val next = store.nextTake.filter(_ <= end)
    // The next wake time can be in the past, and the time doesn't go back.
    time = next.fold(end)(_.max(time))
    if (next.nonEmpty) runToEnd()
  }
}

object TestRuntime {

  /**
    * Starts a fresh model with the first matching implementation of each capability. Missing capabilities and other
    * invalid settings fail at startup.
    */
  def apply[G <: Handler, W <: Subscriber](model: Model[G, W], capabilities: Any*)(
    using formats: Formats[G, W]
  ): TestRuntime[model.type] =
    new TestRuntime[model.type]((store, clock) => new Engine(model, store, formats, capabilities, clock, isTest = true))

  extension [G <: Handler, W <: Subscriber](runtime: TestRuntime[? <: Model[G, W]]) {

    /**
      * Returns the reply or rejection. With an `id`, the same command and context on the same instance or transaction
      * return the original outcome. Changing the command or context throws `IdReuse`.
      */
    def send[D <: Handler, E, A, C](request: Request[D, E, A], context: C = (), id: String | None.type = None)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, C]
    ): Either[E, A] =
      runtime.settle(runtime.engine.send(request, reads.context(context), id))

    /**
      * Asks `query` with `context`, and returns its reply or its rejection.
      */
    def query[D <: Decider, E, A, C](query: Query[D, E, A], context: C = ())(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[query.aggregate.Context, C]
    ): Either[E, A] =
      runtime.engine.query(query, reads.context(context))

    /**
      * Reads a page of instances from `queryAll` or `queryAllBy`.
      */
    def query[D <: StateKeeper, A](page: PageRequest[StateListing[D, A]])(using @unused listed: Model.Lists[G, D]): Page[A] =
      runtime.engine.query(page)

    /**
      * The value of a key of a view, as in `read(Sales(tea))`.
      */
    def read[V <: View[?, ?]](entry: View.Entry[V])(using @unused listed: Model.Lists[W, V]): entry.view.Value = runtime.engine.read(entry)

    /**
      * A page of the keys of a view, as in `read(Sales.newest(10))`.
      */
    def read[V <: View[?, ?], A](page: PageRequest[ViewListing[V, A]])(using @unused listed: Model.Lists[W, V]): Page[A] = runtime.engine.read(page)

    /**
      * Shows the outcome, state change and events without saving anything or checking invariants.
      */
    def inspect[D <: Decider, E, A, C](request: Request[D, E, A], context: C = ())(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, C]
    ): Inspection[request.aggregate.State, E, A, request.aggregate.Event] = {
      val target   = runtime.engine.instancesOf(request.aggregate)
      val before   = target.state(request.id)
      val decision = request.aggregate.run(before, target.callOf(reads.context(context), request.id))(request.decision.decide)
      Inspection(before, decision.outcome, decision.after, decision.events)
    }

    /**
      * The current state of the instance `id` of `aggregate`.
      */
    def state[D <: Decider](aggregate: D, id: aggregate.Id)(using @unused listed: Model.Lists[G, D]): aggregate.State =
      runtime.engine.instancesOf(aggregate).state(id)

    /**
      * Removes the instance and its pending work. Views retain their values. The next command starts from `initial`.
      */
    def delete[D <: Decider](aggregate: D, id: aggregate.Id)(using @unused listed: Model.Lists[G, D]): Unit =
      runtime.settle(runtime.engine.instancesOf(aggregate).delete(id))
  }
}
