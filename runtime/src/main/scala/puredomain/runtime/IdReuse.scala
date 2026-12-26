package puredomain.runtime

/**
  * The rejection of a command whose `id` was already used on the same instance, for another command or with another
  * context. For a transaction, `aggregate` is its name and `instance` is empty.
  */
final case class IdReuse(aggregate: String, instance: String, id: String)
