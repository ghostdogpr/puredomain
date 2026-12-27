package puredomain.runtime

/**
  * Why a runtime couldn't send a command, ask a query or read a view. A rejection isn't a failure. An exception that
  * the model throws reaches the caller as it is.
  */
sealed abstract class RuntimeFailure(message: String, cause: Throwable) extends Exception(message, cause)

/**
  * The store failed. A command may have been saved all the same. If it was sent with an id, it can be sent again with
  * the same id and the same context, and is only applied once.
  */
final case class StoreFailure(cause: Throwable) extends RuntimeFailure(s"The store failed: $cause", cause)

/**
  * A value couldn't be encoded for the store or was refused by it, or a stored one couldn't be decoded.
  */
final case class CodecFailure(cause: Throwable) extends RuntimeFailure(s"A value couldn't be stored or read: $cause", cause)

/**
  * The `id` was already used on the same instance, for another command or with another context, so the command isn't
  * applied. For a transaction, `aggregate` is its name and `instance` is empty. A server that takes the `id` from its
  * clients should answer with the HTTP status 422.
  */
final case class IdReuse(aggregate: String, instance: String, id: String)
  extends RuntimeFailure(
    s"The id $id was already used on ${s"$aggregate $instance".stripTrailing}, for another command or with another context.",
    null
  )

/**
  * The view is still being filled from the history of the aggregates that it reads, because it is new or its version
  * was raised. It can be read once this is done.
  */
final case class RebuildInProgress(view: String)
  extends RuntimeFailure(s"$view is being filled from the history of the aggregates that it reads, and can't be read yet.", null)
