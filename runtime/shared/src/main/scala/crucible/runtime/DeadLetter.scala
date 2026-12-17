package crucible.runtime

/**
  * An event that a policy failed to handle, after its last retry or at once when a run sent another command. Each is its
  * own, even when another shows the same: replaying or dropping one leaves the others.
  */
final class DeadLetter private[runtime] (
  val policy: String,
  val aggregate: String,
  val id: String,
  val event: String,
  val error: String,
  val attempts: Int
)(private[runtime] val letter: String) {

  override def equals(other: Any): Boolean = other match {
    case that: DeadLetter => that.letter == letter
    case _                => false
  }

  override def hashCode: Int = letter.hashCode

  override def toString: String = s"DeadLetter($policy, $aggregate, $id, $event, $error, $attempts)"
}
