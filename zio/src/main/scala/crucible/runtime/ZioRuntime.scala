package crucible.runtime

import scala.annotation.unused

import zio.{IO, Tag, ZIO, ZLayer}

import crucible.{Decider, Model, Query, Request, Subscriber, View}
import crucible.runtime.internal.Engine

/**
  * The runtime of the model `M` for ZIO, as in `ZIO.serviceWithZIO[ZioRuntime[Shop.type]](_.send(Order(order, CheckOut), customer))`.
  * Its effects wait for the store on ZIO's threads for blocking, and fail with a [[RuntimeFailure]] when the store fails.
  * Those that take the types of the model are extensions, which find these types from `M`.
  */
final class ZioRuntime[M <: Model[?, ?, ?]] private (private val engine: Engine.ForModel[M]) {

  /**
    * The events that the policies failed to handle, by any runtime that shares the store.
    */
  def deadLetters: IO[RuntimeFailure, List[DeadLetter]] = ZioRuntime.attempt(engine.deadLetters)

  /**
    * Queues the event of `letter` again for its policy, with a new budget of retries and the same keys. It returns `false`
    * if the letter was replayed or dropped already, or if the policy doesn't read the events of its aggregate any more, and doesn't
    * wait for the policy.
    */
  def replay(letter: DeadLetter): IO[RuntimeFailure, Boolean] = ZioRuntime.attempt(engine.replay(letter))

  /**
    * Removes `letter`, and returns `false` if it was replayed or dropped already.
    */
  def drop(letter: DeadLetter): IO[RuntimeFailure, Boolean] = ZioRuntime.attempt(engine.drop(letter))
}

object ZioRuntime extends ZioSendOnce {

  /**
    * Runs `model` on `store`, until the scope of the layer is closed. Its policies call `capabilities`, each found by the
    * trait it extends, the first one if several do, as in `ZioRuntime.layer(Shop, store, ZioPayments(bank))`, whose methods
    * run their `Task`s with `await`, with the ZIO runtime of the fiber that builds the layer. The [[Json]] codec of each type of the
    * model is derived, unless a `JsonValueCodec` is given here, and a type that has neither is a compile error. The layer
    * dies, naming each problem, when the model can't run with them.
    */
  def layer[C, G <: Model.Member[C], W <: Subscriber](model: Model[C, G, W], store: Store, capabilities: Any*)(
    using formats: Formats[C, G, W],
    tag: Tag[ZioRuntime[model.type]]
  ): ZLayer[Any, RuntimeFailure, ZioRuntime[model.type]] =
    ZLayer.scoped {
      ZIO.runtime[Any].flatMap { runtime =>
        ZIO
          .acquireRelease(attempt(new Engine(model, store, formats, capabilities).start(() => Awaiting.runtime.set(runtime))))(engine =>
            ZIO.attemptBlocking(engine.close()).orDie
          )
          .map(new ZioRuntime[model.type](_))
      }
    }

  private def attempt[A](run: => A): IO[RuntimeFailure, A] = ZIO.attemptBlockingInterrupt(run).refineToOrDie[RuntimeFailure]

  extension [C, G <: Model.Member[C], W <: Subscriber](runtime: ZioRuntime[? <: Model[C, G, W]]) {

    /**
      * Sends `request` with `context`. It fails with the rejection of the command, or with a [[RuntimeFailure]].
      */
    def send[D <: Decider, E, A](request: Request[D, E, A], context: C)(using @unused listed: Model.Lists[G, D]): IO[E | RuntimeFailure, A] =
      reply(runtime.engine.send(request, context))

    /**
      * Sends `request` as above, once: sending it again to the same instance with the same `id` and the same context has
      * the same outcome, without applying it again. With another command, or another context when the aggregate reads one, it
      * fails with an [[IdReuse]].
      */
    def send[D <: Decider, E, A](request: Request[D, E, A], context: C, id: String)(
      using @unused listed: Model.Lists[G, D]
    ): IO[E | IdReuse | RuntimeFailure, A] =
      reply(runtime.engine.send(request, context, id))

    /**
      * Sends `request` as above, in a model whose context is `Unit`.
      */
    def send[D <: Decider, E, A](
      request: Request[D, E, A]
    )(using none: Model.NoContext[C], @unused listed: Model.Lists[G, D]): IO[E | RuntimeFailure, A] =
      runtime.send(request, none.context)

    /**
      * Asks `query` with `context`. It reads the stored state, so it sees every command sent before, by any runtime.
      */
    def query[D <: Decider, E, A](query: Query[D, E, A], context: C)(using @unused listed: Model.Lists[G, D]): IO[E | RuntimeFailure, A] =
      reply(runtime.engine.query(query, context))

    /**
      * Asks `query` as above, in a model whose context is `Unit`.
      */
    def query[D <: Decider, E, A](
      query: Query[D, E, A]
    )(using none: Model.NoContext[C], @unused listed: Model.Lists[G, D]): IO[E | RuntimeFailure, A] =
      runtime.query(query, none.context)

    /**
      * The value of a key of a view, as in `read(Sales(tea))`. The events are folded in the background, so it may not show the
      * last commands yet.
      */
    def read[V <: View[?, ?]](entry: View.Entry[V])(using @unused listed: Model.Lists[W, V]): IO[RuntimeFailure, entry.view.Value] =
      attempt(runtime.engine.read(entry))
  }

  private def reply[E, A](outcome: => Either[E, A]): IO[E | RuntimeFailure, A] = attempt(outcome).flatMap(ZIO.fromEither(_))
}

/**
  * The methods that have a lower priority than those of [[ZioRuntime]]: in a model whose context is a `String`,
  * `send(request, "ann")` sends with a context.
  */
sealed trait ZioSendOnce {
  extension [G <: Model.Member[Unit], W <: Subscriber](runtime: ZioRuntime[? <: Model[Unit, G, W]]) {

    /**
      * Sends `request` once with the id `id`, in a model whose context is `Unit`.
      */
    def send[D <: Decider, E, A](request: Request[D, E, A], id: String)(
      using @unused listed: Model.Lists[G, D]
    ): IO[E | IdReuse | RuntimeFailure, A] =
      ZioRuntime.send(runtime)(request, (), id)
  }
}
