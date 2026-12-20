package crucible.runtime

/**
  * Why a runtime couldn't send a command, ask a query or read a view. A rejection isn't a failure, nor is a bug in the
  * model, whose exception the caller gets as it is.
  */
sealed abstract class RuntimeFailure(message: String, cause: Throwable) extends Exception(message, cause)

/**
  * The store failed. A command may have been saved even so. Sending it again with the same id applies it once.
  */
final case class StoreFailure(cause: Throwable) extends RuntimeFailure(s"The store failed: $cause", cause)

/**
  * A value couldn't be encoded for the store, or a stored one couldn't be decoded.
  */
final case class CodecFailure(cause: Throwable) extends RuntimeFailure(s"A value couldn't be stored or read: $cause", cause)

/**
  * The view named `view` was read before a runtime had filled it from the history of the aggregates that it reads, after the view was
  * added to the model or its version was raised. It can be read once this is done.
  */
final case class RebuildInProgress(view: String)
  extends RuntimeFailure(s"$view is being filled from the history of the aggregates that it reads, and can't be read yet.", null)
