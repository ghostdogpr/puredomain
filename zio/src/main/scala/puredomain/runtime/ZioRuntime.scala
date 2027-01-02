package puredomain.runtime

import scala.annotation.unused
import scala.concurrent.duration.FiniteDuration

import zio.{IO, Tag, ZIO, ZLayer}

import puredomain.{Decider, Model, Page, Query, Request, StateKeeper, Subscriber, View}
import puredomain.internal.{Handler, PageRequest, StateListing, ViewListing}
import puredomain.runtime.internal.Engine

/**
  * Runs model `M` with ZIO. Store operations use the blocking executor. Effects can fail with a `RuntimeFailure` or
  * a command or query rejection.
  */
final class ZioRuntime[M <: Model[?, ?]] private (private val engine: Engine[?, ?]) {

  /**
    * Lists events that policies gave up on across all runtimes sharing the store.
    */
  def deadLetters: IO[RuntimeFailure, List[DeadLetter]] = ZioRuntime.attempt(engine.deadLetters)

  /**
    * Queues the event for another full set of attempts with the original keys. Returns `false` if the letter is gone
    * or the policy no longer handles events from that aggregate.
    */
  def replay(letter: DeadLetter): IO[RuntimeFailure, Boolean] = ZioRuntime.attempt(engine.replay(letter))

  /**
    * Discards the dead letter. Returns `false` if it was already replayed or dropped.
    */
  def drop(letter: DeadLetter): IO[RuntimeFailure, Boolean] = ZioRuntime.attempt(engine.drop(letter))
}

object ZioRuntime {

  /**
    * Runs the model until the layer's scope closes. Each capability uses the first matching implementation and can
    * run tasks with `await`. An invalid model or missing capability causes the layer to die.
    * When adding or rebuilding a view or a `queryAllBy` list, stop older nodes within an hour so the second pass covers
    * their changes.
    */
  def layer[G <: Handler, W <: Subscriber](model: Model[G, W], store: Store, capabilities: Any*)(
    using formats: Formats[G, W],
    tag: Tag[ZioRuntime[model.type]]
  ): ZLayer[Any, RuntimeFailure, ZioRuntime[model.type]] = layer(model, store, Settings(), capabilities*)

  /**
    * Builds the layer with custom `Settings`, such as `Settings(keepOutcomes = 30.days)`.
    */
  def layer[G <: Handler, W <: Subscriber](model: Model[G, W], store: Store, settings: Settings, capabilities: Any*)(
    using formats: Formats[G, W],
    tag: Tag[ZioRuntime[model.type]]
  ): ZLayer[Any, RuntimeFailure, ZioRuntime[model.type]] =
    ZLayer.scoped {
      ZIO.runtime[Any].flatMap { runtime =>
        def open() = new Engine(model, store, formats, capabilities, keepOutcomes = settings.outcomes)
        ZIO
          .acquireRelease(attempt(open().start(() => Awaiting.runtime.set(runtime))))(engine => ZIO.attemptBlocking(engine.close()).orDie)
          .map(new ZioRuntime[model.type](_))
      }
    }

  private def attempt[A](run: => A): IO[RuntimeFailure, A] = ZIO.attemptBlockingInterrupt(run).refineToOrDie[RuntimeFailure]

  extension [G <: Handler, W <: Subscriber](runtime: ZioRuntime[? <: Model[G, W]]) {

    /**
      * Returns the reply or fails with the rejection. Concurrent commands on one instance take effect in sequence.
      * With an `id`, retrying the same command and context on the same instance or transaction returns the original
      * outcome while the store retains it. Reusing the id for a different command or context fails with `IdReuse`.
      * See `Settings` for the retention period.
      */
    def send[D <: Handler, E, A, C](request: Request[D, E, A], context: C = (), id: String | None.type = None)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, C]
    ): IO[E | RuntimeFailure, A] =
      reply(runtime.engine.send(request, reads.context(context), id))

    /**
      * Returns the answer or fails with the rejection. The query sees all commands that completed before it began,
      * including those on other runtimes sharing the store.
      */
    def query[D <: Decider, E, A, C](query: Query[D, E, A], context: C = ())(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[query.aggregate.Context, C]
    ): IO[E | RuntimeFailure, A] =
      reply(runtime.engine.query(query, reads.context(context)))

    /**
      * Reads a page of instances. Reading a `queryAllBy` list during a rebuild fails with `RebuildInProgress`.
      */
    def query[D <: StateKeeper, A](page: PageRequest[StateListing[D, A]])(using @unused listed: Model.Lists[G, D]): IO[RuntimeFailure, Page[A]] =
      attempt(runtime.engine.query(page))

    /**
      * Reads one view entry. Background updates may lag behind commands. A read during a rebuild fails with
      * `RebuildInProgress`.
      */
    def read[V <: View[?, ?]](entry: View.Entry[V])(using @unused listed: Model.Lists[W, V]): IO[RuntimeFailure, entry.view.Value] =
      attempt(runtime.engine.read(entry))

    /**
      * Reads a page of view entries. Keys can change between pages. A read during a rebuild fails with
      * `RebuildInProgress`.
      */
    def read[V <: View[?, ?], A](page: PageRequest[ViewListing[V, A]])(using @unused listed: Model.Lists[W, V]): IO[RuntimeFailure, Page[A]] =
      attempt(runtime.engine.read(page))

    /**
      * Reports the age of the oldest unfinished event or how overdue the oldest scheduled command is, across all
      * runtimes sharing the store. Returns zero when the work is up to date.
      */
    def lag[P <: Decider | Subscriber](part: P)(using @unused listed: Model.Lists[G | W, P]): IO[RuntimeFailure, FiniteDuration] =
      attempt(runtime.engine.lag(part))

    /**
      * Deletes the instance and its pending work after views process its remaining events. Views retain their values.
      * The next command starts from `initial`. Retry the deletion if it fails.
      */
    def delete[D <: Decider](aggregate: D, id: aggregate.Id)(using @unused listed: Model.Lists[G, D]): IO[RuntimeFailure, Unit] =
      attempt(runtime.engine.instancesOf(aggregate).delete(id))
  }

  private def reply[E, A](outcome: => Either[E, A]): IO[E | RuntimeFailure, A] = attempt(outcome).flatMap(ZIO.fromEither(_))
}
