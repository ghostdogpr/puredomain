package puredomain.runtime

/**
  * An infrastructure failure. Business rejections use the command or query's error type. Exceptions thrown by the
  * model propagate unchanged.
  */
sealed abstract class RuntimeFailure(message: String, cause: Throwable) extends Exception(message, cause)

/**
  * The store failed and may have committed the command. If it had an id, retry with the same id and context to avoid
  * applying it twice.
  */
final case class StoreFailure(cause: Throwable) extends RuntimeFailure(s"The store failed: $cause", cause)

/**
  * Encoding or decoding failed, or the store rejected the encoded value.
  */
final case class CodecFailure(cause: Throwable) extends RuntimeFailure(s"A value couldn't be stored or read: $cause", cause)

/**
  * The id already identifies a different command or context on this instance. The runtime leaves the original outcome
  * intact. For transactions, `aggregate` is the transaction name and `instance` is empty.
  */
final case class IdReuse(aggregate: String, instance: String, id: String)
  extends RuntimeFailure(
    s"The id $id was already used on ${s"$aggregate $instance".stripTrailing}, for another command or with another context.",
    null
  )

/**
  * The view is being built or rebuilt. Retry the read once the rebuild finishes.
  */
final case class RebuildInProgress(view: String)
  extends RuntimeFailure(s"$view is being filled from the aggregates that it reads, and can't be read yet.", null)
