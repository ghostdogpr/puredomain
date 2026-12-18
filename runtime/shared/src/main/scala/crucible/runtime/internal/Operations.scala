package crucible.runtime.internal

import scala.util.control.NonFatal

import kyo.compat.*

import crucible.runtime.{CodecFailure, RuntimeFailure, Store, StoreFailure}
import crucible.runtime.Store.*

/**
  * Runs the operations of a store and of its formats, whose failures are the runtime's. Anything else that fails, such as
  * a bug in the model, is left as it is.
  */
private[runtime] object Operations {

  // The operation is called each time the CIO runs, and what it throws instead of returning a CIO that fails is a
  // StoreFailure too.
  def useStore[S, A](store: S)(operation: S => CIO[A]): CIO[A] = CIO.unit
    .flatMap { _ =>
      try operation(store)
      catch { case NonFatal(error) => CIO.fail(error) }
    }
    .mapError {
      case known: RuntimeFailure => known
      case error                 => StoreFailure(error)
    }

  def release[V](store: Store { type Stored = V })(claim: Claim[V]): CIO[Unit] =
    useStore(store)(_.write(Batch(queues = Queues(finish = Some((claim = claim, done = 0)))))).unit

  /**
    * Encodes or decodes values with `conversion`.
    */
  def runCodec[A](conversion: => A): CIO[A] = CIO.defer(conversion).mapError(CodecFailure(_))
}
