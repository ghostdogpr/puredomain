package crucible.runtime.internal

import crucible.runtime.IdReuse

/**
  * The id that a command is sent with, and what its sender makes of an id that another command has used.
  */
final private[crucible] case class CommandId[+E](text: String, reject: IdReuse -> E)
