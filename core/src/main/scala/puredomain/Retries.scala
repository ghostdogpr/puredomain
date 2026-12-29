package puredomain

import scala.language.experimental.safe

/**
  * A policy gets up to `attempts` tries per event, including the first. The delay starts at `first` and doubles up to
  * `max`. If the last attempt fails, the event goes to `onFailure`.
  */
final case class Retries(attempts: Int, first: Duration, max: Duration)

object Retries {

  /**
    * By default, a policy makes up to 10 attempts over about 9 minutes.
    */
  val default: Retries = Retries(attempts = 10, first = 1.second, max = 10.minutes)

  /**
    * A single attempt, which never runs twice, even after a crash.
    */
  val none: Retries = Retries(attempts = 1, first = 0.seconds, max = 0.seconds)
}
