package crucible.runtime

import zio.{IO, Tag, ZIO, ZLayer}

import crucible.{Model, Request, Subscriber}
import crucible.runtime.internal.Engine

/**
  * The runtime of the model `M`, as in `ZIO.serviceWithZIO[Runtime[Shop.type]](_.send(Order(order, CheckOut), customer))`.
  */
final class Runtime[M <: Model[?, ?, ?]] private (private val engine: Engine.ForModel[M])

object Runtime {

  /**
    * Runs `model` on `store`, until the scope of the layer is closed. The store must be able to keep every type of the model,
    * or this is a compile error.
    */
  def layer[C, G <: Model.Member[C], W <: Subscriber](model: Model[C, G, W], store: Store)(
    using formats: Formats[C, G, W, store.Stored, store.Format],
    tag: Tag[Runtime[model.type]]
  ): ZLayer[Any, RuntimeFailure, Runtime[model.type]] =
    ZLayer.scoped {
      ZIO
        .acquireRelease(ZIO.suspendSucceed(Engine.open(model, store, formats, Nil, None).lower.refineToOrDie[RuntimeFailure]))(_.close.lower.orDie)
        .map(new Runtime[model.type](_))
    }

  extension [C, G <: Model.Member[C], W <: Subscriber](runtime: Runtime[? <: Model[C, G, W]]) {

    /**
      * Sends `request` with `context`. It fails with the rejection of the command, or with a [[RuntimeFailure]] when the
      * store fails.
      */
    def send[E, A](request: Request[G, E, A], context: C): IO[E | RuntimeFailure, A] =
      runtime.engine.send(request, context, None).lower.refineToOrDie[RuntimeFailure].flatMap(ZIO.fromEither(_))
  }
}
