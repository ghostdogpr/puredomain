package crucible.runtime.internal

import crucible.runtime.Store
import crucible.runtime.Store.*

/**
  * What a runtime does in the background with the entries of `queue`. `handle` finishes those that it did, and `describe` says
  * what it does for an id. Work that runs code of the application, such as a policy's handling, runs `apart` from the
  * background's steps.
  */
final private[runtime] class Work[V](val queue: String, val apart: Boolean)(val describe: V => String)(val handle: Claim[V] => Unit)

private[runtime] object Work {

  /**
    * Writes `values` and finishes the claim of `finish`, or releases the claim if another write changed what they expect.
    */
  def finish[V](store: Store { type Stored = V }, finish: Finish[V], values: Values[V] = Values[V]()): Unit =
    store.write(Batch(values, queues = Queues(finish = Some(finish)))) match {
      case Result.Done => ()
      case _           => release(store, finish.claim)
    }

  /**
    * Finishes `claim` without removing any of its entries, so that they can be taken again at once.
    */
  def release[V](store: Store { type Stored = V }, claim: Claim[V]): Unit =
    store.write(Batch(queues = Queues(finish = Some(Finish.Remove(claim, 0))))): Unit
}
