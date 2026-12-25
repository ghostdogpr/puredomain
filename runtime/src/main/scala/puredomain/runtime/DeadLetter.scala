package puredomain.runtime

/**
  * An event that a policy gave up on. `id` identifies the dead letter itself, and `instance` is the id of the instance
  * that emitted the event.
  */
final case class DeadLetter(id: String, policy: String, aggregate: String, instance: String, event: String, error: String, attempts: Int)
