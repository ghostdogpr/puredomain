package puredomain

import java.time.Instant

import scala.language.experimental.safe

/**
  * Identifies an event within a view, even after a rebuild. `time` is when the command emitted the event.
  */
final case class EventId(time: Instant, value: String)
