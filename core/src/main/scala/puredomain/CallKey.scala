package puredomain

import scala.compiletime.summonInline
import scala.language.experimental.safe

/**
  * A policy gets the same key each time it handles a given event. Pass `key` to the provider as an idempotency key so
  * retries return the original result.
  */
final class CallKey(val key: String) {

  /**
    * Derives a distinct key for another operation on the same event, as in `call("refund").key`.
    */
  def apply(suffix: String): CallKey = new CallKey(s"$key/$suffix")
}

object CallKey {

  // Inline, so that a call outside a policy fails with the error of `Policy.Job`.
  inline given handling: CallKey = summonInline[Policy.Job[Nothing]].key
}
