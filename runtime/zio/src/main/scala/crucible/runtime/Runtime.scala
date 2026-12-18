package crucible.runtime

import kyo.compat.CIO
import zio.{IO, Tag, ZIO, ZLayer}

import crucible.{Model, Query, Request, Subscriber, View}
import crucible.runtime.internal.Engine

/**
  * The runtime of the model `M`, as in `ZIO.serviceWithZIO[Runtime[Shop.type]](_.send(Order(order, CheckOut), customer))`.
  * Its effects fail with a [[RuntimeFailure]] when the store fails. Those that take the types of the model are extensions,
  * which find these types from `M`.
  */
final class Runtime[M <: Model[?, ?, ?]] private (private val engine: Engine.ForModel[M]) {

  /**
    * The events that the policies failed to handle, by any runtime that shares the store.
    */
  def deadLetters: IO[RuntimeFailure, List[DeadLetter]] = Runtime.refineFailures(engine.deadLetters)

  /**
    * Queues the event of `letter` again for its policy, with a new budget of retries and the same keys. It returns `false`
    * if the letter was replayed or dropped already, and doesn't wait for the policy.
    */
  def replay(letter: DeadLetter): IO[RuntimeFailure, Boolean] = Runtime.refineFailures(engine.replay(letter))

  /**
    * Removes `letter`, and returns `false` if it was replayed or dropped already.
    */
  def drop(letter: DeadLetter): IO[RuntimeFailure, Boolean] = Runtime.refineFailures(engine.drop(letter))
}

object Runtime extends SendOnce {

  /**
    * Runs `model` on `store`, until the scope of the layer is closed. Its policies call `capabilities`, each found by the
    * trait it extends, as in `Runtime.layer(Shop, store, ZioPayments(bank))`, whose methods run their `Task`s with `await`.
    * The store must be able to keep every type of the model, or this is a compile error. The layer dies, naming each
    * problem, when the model can't run with them.
    */
  def layer[C, G <: Model.Member[C], W <: Subscriber](model: Model[C, G, W], store: Store, capabilities: Any*)(
    using formats: Formats[C, G, W, store.Stored, store.Format],
    tag: Tag[Runtime[model.type]]
  ): ZLayer[Any, RuntimeFailure, Runtime[model.type]] =
    ZLayer.scoped {
      ZIO
        .acquireRelease(ZIO.suspendSucceed(refineFailures(Engine.open(model, store, formats, capabilities))))(_.close.lower.orDie)
        .map(new Runtime[model.type](_))
    }

  private def refineFailures[A](io: CIO[A]): IO[RuntimeFailure, A] = io.lower.refineToOrDie[RuntimeFailure]

  extension [C, G <: Model.Member[C], W <: Subscriber](runtime: Runtime[? <: Model[C, G, W]]) {

    /**
      * Sends `request` with `context`. It fails with the rejection of the command, or with a [[RuntimeFailure]].
      */
    def send[E, A](request: Request[G, E, A], context: C): IO[E | RuntimeFailure, A] = reply(runtime.engine.send(request, context, None))

    /**
      * Sends `request` as above, once: sending it again to the same instance with the same `id` and the same context has
      * the same outcome, without applying it again. With another command or another context, it fails with an [[IdReuse]].
      */
    def send[E, A](request: Request[G, E, A], context: C, id: String): IO[E | RuntimeFailure, A] =
      reply(runtime.engine.send(request, context, Some(id)))

    /**
      * Sends `request` as above, in a model whose context is `Unit`.
      */
    def send[E, A](request: Request[G, E, A])(using none: Model.NoContext[C]): IO[E | RuntimeFailure, A] = runtime.send(request, none.context)

    /**
      * Asks `query` with `context`. It reads the stored state, so it sees every command sent before, by any runtime.
      */
    def query[E, A](query: Query[G, E, A], context: C): IO[E | RuntimeFailure, A] = reply(runtime.engine.query(query, context))

    /**
      * Asks `query` as above, in a model whose context is `Unit`.
      */
    def query[E, A](query: Query[G, E, A])(using none: Model.NoContext[C]): IO[E | RuntimeFailure, A] = runtime.query(query, none.context)

    /**
      * The value of a key of a view, as in `read(Sales(tea))`. The events are folded in the background, so it may not show the
      * last commands yet.
      */
    def read(entry: View.Entry[W & View[?, ?]]): IO[RuntimeFailure, entry.view.Value] = refineFailures(runtime.engine.read(entry))
  }

  private def reply[E, A](outcome: CIO[Either[E, A]]): IO[E | RuntimeFailure, A] = refineFailures(outcome).flatMap(ZIO.fromEither(_))
}

/**
  * The methods that have a lower priority than those of [[Runtime]]: in a model whose context is a `String`,
  * `send(request, "ann")` sends with a context.
  */
sealed trait SendOnce {
  extension [G <: Model.Member[Unit], W <: Subscriber](runtime: Runtime[? <: Model[Unit, G, W]]) {

    /**
      * Sends `request` once with the id `id`, in a model whose context is `Unit`.
      */
    def send[E, A](request: Request[G, E, A], id: String): IO[E | RuntimeFailure, A] = Runtime.send(runtime)(request, (), id)
  }
}
