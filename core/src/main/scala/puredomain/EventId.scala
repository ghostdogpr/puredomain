package puredomain

import java.time.Instant

import scala.language.experimental.safe

/**
  * Identifies an event among those that a view reads, and stays the same when the view is computed again. `time` is when
  * the event was emitted.
  */
final case class EventId(time: Instant, value: String)
