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
  * The command was sent with the id of another one, or of the same one with another context, to an aggregate that reads one.
  */
final case class IdReuse(aggregate: String, instance: String, id: String)
  extends RuntimeFailure(
    s"$aggregate $instance was already sent another command, or another context, with the id $id. Give each command its own id.",
    null
  )
