package puredomain.runtime

import scala.concurrent.duration.FiniteDuration

import puredomain.{Model, Subscriber}
import puredomain.internal.Handler
import puredomain.runtime.internal.Engine

// Runtimes with what applications can't choose, such as `Runtime.withLease(1.second)(model, store, capabilities)`.
extension (runtimes: Runtime.type) {

  def withLease[G <: Handler, W <: Subscriber](lease: FiniteDuration)(model: Model[G, W], store: Store, capabilities: Any*)(
    using formats: Formats[G, W]
  ): Runtime[model.type] = new Runtime[model.type](new Engine(model, store, formats, capabilities, lease = lease).start())

  // `clock` gives the time that commands read, in milliseconds.
  def withClock[G <: Handler, W <: Subscriber](clock: () => Long)(model: Model[G, W], store: Store, capabilities: Any*)(
    using formats: Formats[G, W]
  ): Runtime[model.type] = new Runtime[model.type](new Engine(model, store, formats, capabilities, clock).start())
}
