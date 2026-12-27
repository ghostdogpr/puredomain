package puredomain.runtime.internal

import puredomain.runtime.IdReuse
import puredomain.runtime.Store.Claim

// `reject` turns an IdReuse into a rejection, or throws.
final private[puredomain] case class CommandId[+E](text: String, reject: IdReuse -> E, sender: Option[Sender] = None)

// The task of the policy that sends a command.
final private[puredomain] case class Sender(claim: Claim, receipts: String)
