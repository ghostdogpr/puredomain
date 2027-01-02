package puredomain

import java.time.{Instant, LocalDate}

import scala.language.experimental.safe

/**
  * A length of time, as in `30.minutes`. Safe mode doesn't allow the durations of Scala's library.
  */
final case class Duration private[puredomain] (millis: Long) {
  def +(other: Duration): Duration = Duration(millis + other.millis)
  def -(other: Duration): Duration = Duration(millis - other.millis)
  def *(times: Int): Duration      = Duration(millis * times)

  def <(other: Duration): Boolean  = millis < other.millis
  def <=(other: Duration): Boolean = millis <= other.millis
  def >(other: Duration): Boolean  = millis > other.millis
  def >=(other: Duration): Boolean = millis >= other.millis
}

extension (n: Int) {
  def seconds: Duration = Duration(n * 1_000L)
  def minutes: Duration = Duration(n * 60_000L)
  def hours: Duration   = Duration(n * 3_600_000L)
  def days: Duration    = Duration(n * 86_400_000L)

  def second: Duration = n.seconds
  def minute: Duration = n.minutes
  def hour: Duration   = n.hours
  def day: Duration    = n.days
}

extension (instant: Instant) {
  def +(duration: Duration): Instant = instant.plusMillis(duration.millis)
  def -(duration: Duration): Instant = instant.minusMillis(duration.millis)
  def -(other: Instant): Duration    = Duration(instant.toEpochMilli - other.toEpochMilli)

  def <(other: Instant): Boolean  = instant.isBefore(other)
  def <=(other: Instant): Boolean = !instant.isAfter(other)
  def >(other: Instant): Boolean  = instant.isAfter(other)
  def >=(other: Instant): Boolean = !instant.isBefore(other)
}

extension (date: LocalDate) {
  def daysUntil(other: LocalDate): Long = other.toEpochDay - date.toEpochDay

  def <(other: LocalDate): Boolean  = date.isBefore(other)
  def <=(other: LocalDate): Boolean = !date.isAfter(other)
  def >(other: LocalDate): Boolean  = date.isAfter(other)
  def >=(other: LocalDate): Boolean = !date.isBefore(other)
}
