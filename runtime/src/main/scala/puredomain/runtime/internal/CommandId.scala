package puredomain.runtime.internal

import puredomain.runtime.IdReuse
import puredomain.runtime.Store.Claim

// `reject` turns an IdReuse into a rejection, or throws. `sender` is the task of the policy that sends the command.
final private[puredomain] case class CommandId[+E](text: String, reject: IdReuse -> E, sender: Option[Claim] = None)
