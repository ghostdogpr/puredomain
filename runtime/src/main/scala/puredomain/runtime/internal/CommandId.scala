package puredomain.runtime.internal

import scala.concurrent.duration.FiniteDuration

import puredomain.runtime.Store.Key

final private[puredomain] case class CommandId(text: String, outcome: Key, keep: Option[FiniteDuration] = None, sender: Option[Claim] = None)
