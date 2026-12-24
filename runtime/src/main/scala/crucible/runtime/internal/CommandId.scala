package crucible.runtime.internal

import crucible.runtime.IdReuse
import crucible.runtime.Store.Claim

// `reject` turns an IdReuse into a rejection, or throws. `sender` is the task of the policy that sends the command.
final private[crucible] case class CommandId[+E](text: String, reject: IdReuse -> E, sender: Option[Claim] = None)
