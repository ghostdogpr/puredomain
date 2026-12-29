package puredomain.runtime

import scala.concurrent.duration.{Duration, DurationInt, FiniteDuration}

/**
  * `keepOutcomes` controls how long the store retains outcomes for commands sent with an id. Once removed, the id can
  * be used again. Use `Duration.Inf` to retain outcomes indefinitely.
  */
final case class Settings(keepOutcomes: Duration = 7.days) {
  private[puredomain] def outcomes: Option[FiniteDuration] = Some(keepOutcomes).collect { case duration: FiniteDuration => duration }
}
