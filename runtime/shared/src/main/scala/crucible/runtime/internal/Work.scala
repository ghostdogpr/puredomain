package crucible.runtime.internal

import kyo.compat.*

import crucible.runtime.Store.Claim

/**
  * What a runtime does in the background with the entries of `queue`. `handle` finishes those that it did, and `describe` says
  * what it does for an id.
  */
final private[runtime] class Work[V](val queue: String)(val describe: V => String)(val handle: Claim[V] => CIO[Unit])
