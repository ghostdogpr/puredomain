package puredomain.runtime.internal

import scala.concurrent.duration.FiniteDuration

import puredomain.runtime.Store.Key

// `outcome` is the key of the outcome of the command, which is kept for `keep` if it is given. `sender` is the task of the
// policy that sends it, if there is one.
final private[puredomain] case class CommandId(text: String, outcome: Key, keep: Option[FiniteDuration] = None, sender: Option[Claim] = None)
