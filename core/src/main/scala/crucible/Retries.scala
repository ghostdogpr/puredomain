package crucible

import scala.language.experimental.safe

/**
  * How a runtime tries an event again after a policy fails to handle it. It makes up to `attempts` attempts, including
  * the first one. It waits `first` before the second one, then twice as long each time, up to `max`. After the last
  * one, the event becomes a dead letter:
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
    * The default of a policy: 10 attempts over about 9 minutes.
    */
  val default: Retries = Retries(attempts = 10, first = 1.second, max = 10.minutes)
}
