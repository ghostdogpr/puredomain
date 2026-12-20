package crucible.runtime

/**
  * The rejection of a command that was sent with the id of another one, or of the same one with another context, to an aggregate that
  * reads one.
  */
final case class IdReuse(aggregate: String, instance: String, id: String)
