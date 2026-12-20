package crucible.runtime

import scala.concurrent.duration.FiniteDuration

import crucible.{Decider, Model, Subscriber}
import crucible.runtime.internal.Engine

extension (runtimes: Runtime.type) {

  /**
    * Runs `model` as `Runtime(model, store, capabilities)` does, with leases of `lease`, which applications can't choose, so that a
    * test doesn't wait long for what a crash leaves.
    */
  def withLease[G <: Decider, W <: Subscriber](lease: FiniteDuration)(model: Model[G, W], store: Store, capabilities: Any*)(
    using formats: Formats[G, W]
  ): Runtime[model.type] = new Runtime[model.type](new Engine(model, store, formats, capabilities, lease = lease).start())
}
