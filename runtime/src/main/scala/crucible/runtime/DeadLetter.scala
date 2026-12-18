package crucible.runtime

/**
  * An event that a policy failed to handle, after its last retry or at once when a run sent another command. `id` is its
  * own, so replaying or dropping it leaves the others, even one that shows the same event. `instance` is the id of the
  * instance that emitted the event.
  */
final case class DeadLetter(id: String, policy: String, aggregate: String, instance: String, event: String, error: String, attempts: Int)
