package puredomain.runtime

import scala.annotation.unused
import scala.concurrent.duration.FiniteDuration

export purelogic.Abort
export purelogic.syntax.orFail

import puredomain.{Decider, Model, Page, Query, Request, StateKeeper, Subscriber, View}
import puredomain.internal.{Handler, PageRequest, StateListing, ViewListing}
import puredomain.runtime.internal.Engine

/**
  * Runs model `M` on the calling thread. Use virtual threads because store operations block. The runtime throws
  * [[RuntimeFailure]] on infrastructure errors and reports business rejections through `Abort`.
  */
final class Runtime[M <: Model[?, ?]] private[puredomain] (private val engine: Engine[?, ?]) extends AutoCloseable {

  /**
    * Stops background work on this runtime. Other runtimes sharing the store can continue it.
    */
  def close(): Unit = engine.close()

  /**
    * Lists events that policies gave up on across all runtimes sharing the store.
    */
  def deadLetters: List[DeadLetter] = engine.deadLetters

  /**
    * Queues the event for another full set of attempts with the original keys. Returns `false` if the letter is gone
    * or the policy no longer handles events from that aggregate.
    */
  def replay(letter: DeadLetter): Boolean = engine.replay(letter)

  /**
    * Discards the dead letter. Returns `false` if it was already replayed or dropped.
    */
  def drop(letter: DeadLetter): Boolean = engine.drop(letter)
}

object Runtime {

  /**
    * Starts the model on a store that other runtimes can share. Each capability uses the first matching
    * implementation. Startup throws `IllegalArgumentException` for an invalid model or missing capability and
    * [[StoreFailure]] for store errors.
    *
    * When adding or rebuilding a view or a `queryAllBy` list, stop older nodes within an hour. The runtime makes one more
    * pass after an hour to pick up changes from those nodes.
    */
  def apply[G <: Handler, W <: Subscriber](model: Model[G, W], store: Store, capabilities: Any*)(
    using formats: Formats[G, W]
  ): Runtime[model.type] = apply(model, store, Settings(), capabilities*)

  /**
    * Starts the runtime with custom [[Settings]], such as `Settings(keepOutcomes = 30.days)`.
    */
  def apply[G <: Handler, W <: Subscriber](model: Model[G, W], store: Store, settings: Settings, capabilities: Any*)(
    using formats: Formats[G, W]
  ): Runtime[model.type] =
    new Runtime[model.type](new Engine(model, store, formats, capabilities, keepOutcomes = settings.outcomes).start())

  extension [G <: Handler, W <: Subscriber](runtime: Runtime[? <: Model[G, W]]) {

    /**
      * Returns the reply or rejects through `Abort`. Concurrent commands on one instance take effect in sequence.
      * With an `id`, retrying the same command and context on the same instance or transaction returns the original
      * outcome while the store retains it. Reusing the id for a different command or context throws [[IdReuse]]. See
      * [[Settings]] for the retention period.
      */
    def send[D <: Handler, E, A, C](request: Request[D, E, A], context: C = (), id: String | None.type = None)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, C],
      covers: Covers[E]
    ): A =
      covers(runtime.engine.send(request, reads.context(context), id))

    /**
      * Returns the answer or rejects through `Abort`. The query sees all commands that completed before it began,
      * including those on other runtimes sharing the store.
      */
    def query[D <: Decider, E, A, C](query: Query[D, E, A], context: C = ())(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[query.aggregate.Context, C],
      covers: Covers[E]
    ): A =
      covers(runtime.engine.query(query, reads.context(context)))

    /**
      * Reads a page of instances. Reading a `queryAllBy` list during a rebuild throws [[RebuildInProgress]].
      */
    def query[D <: StateKeeper, A](page: PageRequest[StateListing[D, A]])(using @unused listed: Model.Lists[G, D]): Page[A] =
      runtime.engine.query(page)

    /**
      * Reads one view entry. Background updates may lag behind commands. A read during a rebuild throws
      * [[RebuildInProgress]].
      */
    def read[V <: View[?, ?]](entry: View.Entry[V])(using @unused listed: Model.Lists[W, V]): entry.view.Value = runtime.engine.read(entry)

    /**
      * Reads a page of view entries. Keys can change between pages. A read during a rebuild throws
      * [[RebuildInProgress]].
      */
    def read[V <: View[?, ?], A](page: PageRequest[ViewListing[V, A]])(using @unused listed: Model.Lists[W, V]): Page[A] = runtime.engine.read(page)

    /**
      * Reports the age of the oldest unfinished event or how overdue the oldest scheduled command is, across all
      * runtimes sharing the store. Returns zero when the work is up to date.
      */
    def lag[P <: Decider | Subscriber](part: P)(using @unused listed: Model.Lists[G | W, P]): FiniteDuration = runtime.engine.lag(part)

    /**
      * Deletes the instance and its pending work after views process its remaining events. Views retain their values.
      * The next command starts from `initial`. Retry the deletion if it fails.
      */
    def delete[D <: Decider](aggregate: D, id: aggregate.Id)(using @unused listed: Model.Lists[G, D]): Unit =
      runtime.engine.instancesOf(aggregate).delete(id)
  }
}
