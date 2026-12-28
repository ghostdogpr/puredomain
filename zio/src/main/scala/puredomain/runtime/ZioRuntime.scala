package puredomain.runtime

import scala.annotation.unused
import scala.concurrent.duration.FiniteDuration

import zio.{IO, Tag, ZIO, ZLayer}

import puredomain.{Decider, Model, Page, Query, Request, Subscriber, View}
import puredomain.internal.{Handler, PageRequest}
import puredomain.runtime.internal.Engine

/**
  * The runtime of the model `M` for ZIO:
  * {{{
  * ZIO.serviceWithZIO[ZioRuntime[Shop.type]](_.send(Order(order, CheckOut), customer))
  * }}}
  * Its effects wait for the store on ZIO's blocking threads, and fail with a [[RuntimeFailure]] when they can't do
  * their work, such as when the store fails.
  */
final class ZioRuntime[M <: Model[?, ?]] private (private val engine: Engine.ForModel[M]) {

  /**
    * The events that the policies of this model gave up on, in any runtime that shares the store.
    */
  def deadLetters: IO[RuntimeFailure, List[DeadLetter]] = ZioRuntime.attempt(engine.deadLetters)

  /**
    * Gives the event of `letter` to its policy again, with all its retries and the same keys, and doesn't wait for the
    * policy. It returns `false` if the letter was already replayed or dropped, or if the policy doesn't read the events
    * of the letter's aggregate any more.
    */
  def replay(letter: DeadLetter): IO[RuntimeFailure, Boolean] = ZioRuntime.attempt(engine.replay(letter))

  /**
    * Removes `letter`. It returns `false` if the letter was already replayed or dropped.
    */
  def drop(letter: DeadLetter): IO[RuntimeFailure, Boolean] = ZioRuntime.attempt(engine.drop(letter))
}

object ZioRuntime {

  /**
    * Runs `model` on `store` until the scope of the layer is closed. A policy that needs a capability gets the first of
    * `capabilities` that implements it:
    * {{{
    * ZioRuntime.layer(Shop, store, ZioPayments(bank))
    * }}}
    * The methods of a capability run their `Task`s with `await`. The rest works as in [[Runtime.apply]], except that
    * the layer dies with the exception that names each problem when the model can't run.
    */
  def layer[G <: Handler, W <: Subscriber](model: Model[G, W], store: Store, capabilities: Any*)(
    using formats: Formats[G, W],
    tag: Tag[ZioRuntime[model.type]]
  ): ZLayer[Any, RuntimeFailure, ZioRuntime[model.type]] = layer(model, store, Settings(), capabilities*)

  /**
    * The same as the other `layer`, with other settings than the default ones:
    * {{{
    * ZioRuntime.layer(Shop, store, Settings(keepOutcomes = 30.days), ZioPayments(bank))
    * }}}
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
      * Sends `request` with `context`, and returns its reply or fails with its rejection. Commands that are sent to one
      * instance at the same time, by any runtime, have the same effect as if they were sent one after the other.
      */
    def send[D <: Handler, E, A, C](request: Request[D, E, A], context: C)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, C]
    ): IO[E | RuntimeFailure, A] =
      reply(runtime.engine.send(request, reads.context(context)))

    /**
      * Sends `request` once. If it is sent again to the same instance with the same `id` and the same context, it isn't
      * applied again and has the same outcome. If the `id` was used for another command or with another context, it
      * fails with an [[IdReuse]]. The `id` is new again once the outcome is removed, as [[Settings]] says.
      */
    def send[D <: Handler, E, A, C](request: Request[D, E, A], context: C, id: String)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, C]
    ): IO[E | RuntimeFailure, A] =
      reply(runtime.engine.send(request, reads.context(context), id))

    /**
      * Sends `request` to an aggregate that reads no context.
      */
    def send[D <: Handler, E, A](request: Request[D, E, A])(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, Unit]
    ): IO[E | RuntimeFailure, A] =
      runtime.send(request, ())

    /**
      * Sends `request` once, to an aggregate that reads no context.
      */
    def send[D <: Handler { type Context = Unit }, E, A](request: Request[D, E, A], id: String)(
      using @unused listed: Model.Lists[G, D]
    ): IO[E | RuntimeFailure, A] =
      runtime.send(request, (), id)

    /**
      * Asks `query` with `context`, and returns its reply or fails with its rejection. It sees every command that has
      * already returned, in any runtime that shares the store.
      */
    def query[D <: Decider, E, A, C](query: Query[D, E, A], context: C)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[query.aggregate.Context, C]
    ): IO[E | RuntimeFailure, A] =
      reply(runtime.engine.query(query, reads.context(context)))

    /**
      * Asks `query` to an aggregate that reads no context.
      */
    def query[D <: Decider, E, A](query: Query[D, E, A])(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[query.aggregate.Context, Unit]
    ): IO[E | RuntimeFailure, A] =
      runtime.query(query, ())

    /**
      * The value of a key of a view, as in `read(Sales(tea))`. Views are updated in the background, so it may not show
      * the last commands yet. It fails with a [[RebuildInProgress]] while a view that is new, or whose version was
      * raised, is being filled.
      */
    def read[V <: View[?, ?]](entry: View.Entry[V])(using @unused listed: Model.Lists[W, V]): IO[RuntimeFailure, entry.view.Value] =
      attempt(runtime.engine.read(entry))

    /**
      * A page of the keys of a view, as in `read(Sales.newest(10))`. The keys can change from one page to the next. It
      * fails with a [[RebuildInProgress]] as for a single key.
      */
    def read[V <: View[?, ?], A](page: PageRequest[V, A])(using @unused listed: Model.Lists[W, V]): IO[RuntimeFailure, Page[A]] =
      attempt(runtime.engine.read(page))

    /**
      * How late a view, a policy or an aggregate is, or 0 if it is up to date: the age of the oldest event that the view
      * or the policy hasn't finished, or how late the oldest scheduled command of the aggregate is. It covers all the
      * runtimes that share the store.
      */
    def lag[P <: Decider | Subscriber](part: P)(using @unused listed: Model.Lists[G | W, P]): IO[RuntimeFailure, FiniteDuration] =
      attempt(runtime.engine.lag(part))

    /**
      * Deletes the instance `id` of `aggregate` with the work that it still has, and succeeds once its data is gone. It
      * then starts from `initial` again. The views first handle its last events, and keep their values. If this
      * fails, run it again.
      */
    def delete[D <: Decider](aggregate: D, id: aggregate.Id)(using @unused listed: Model.Lists[G, D]): IO[RuntimeFailure, Unit] =
      attempt(runtime.engine.instancesOf(aggregate).delete(id))
  }

  private def reply[E, A](outcome: => Either[E, A]): IO[E | RuntimeFailure, A] = attempt(outcome).flatMap(ZIO.fromEither(_))
}
