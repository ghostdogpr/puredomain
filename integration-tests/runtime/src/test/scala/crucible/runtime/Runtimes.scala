package crucible.runtime

import scala.concurrent.duration.FiniteDuration

import crucible.{Decider, Model, Subscriber}
import crucible.runtime.internal.Engine

/**
  * Runtimes with what applications can't choose, such as `Runtime.withLease(1.second)(model, store, capabilities)`.
  */
extension (runtimes: Runtime.type) {

  def withLease[G <: Decider, W <: Subscriber](lease: FiniteDuration)(model: Model[G, W], store: Store, capabilities: Any*)(
    using formats: Formats[G, W]
  ): Runtime[model.type] = new Runtime[model.type](new Engine(model, store, formats, capabilities, lease = lease).start())

  /**
    * The times that commands read are those of `clock`, in milliseconds.
    */
  def withClock[G <: Decider, W <: Subscriber](clock: () => Long)(model: Model[G, W], store: Store, capabilities: Any*)(
    using formats: Formats[G, W]
  ): Runtime[model.type] = new Runtime[model.type](new Engine(model, store, formats, capabilities, clock).start())
}
