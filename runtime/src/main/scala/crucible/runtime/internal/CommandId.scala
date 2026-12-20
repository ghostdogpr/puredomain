package crucible.runtime.internal

import crucible.runtime.IdReuse

// `reject` turns an IdReuse into a rejection, or throws.
final private[crucible] case class CommandId[+E](text: String, reject: IdReuse -> E)
