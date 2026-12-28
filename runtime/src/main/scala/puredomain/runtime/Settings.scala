package puredomain.runtime

import scala.concurrent.duration.{Duration, DurationInt, FiniteDuration}

/**
  * What an application can choose for a runtime. `keepOutcomes` is how long the store keeps the outcome of a command that
  * this runtime receives with an id, or `Duration.Inf` to never remove it. After that, the id is new again.
  */
final case class Settings(keepOutcomes: Duration = 7.days) {
  private[puredomain] def outcomes: Option[FiniteDuration] = Some(keepOutcomes).collect { case duration: FiniteDuration => duration }
}
