package crucible

import scala.language.experimental.safe

/**
  * How a runtime retries a policy's handling of an event that fails: `attempts` tries in all, waiting `first` before the
  * second, then twice as long each time, up to `max`. After the last, the event becomes a dead letter:
  * {{{
  * object Billing extends Policy[Payments] {
  *   override val retries = Retries(attempts = 5, first = 1.second, max = 1.minute)
  *   ...
  * }
  * }}}
  */
final case class Retries(attempts: Int, first: Duration, max: Duration)

object Retries {

  /**
    * The retries of a policy that doesn't override them.
    */
  val default: Retries = Retries(attempts = 10, first = 1.second, max = 10.minutes)
}
