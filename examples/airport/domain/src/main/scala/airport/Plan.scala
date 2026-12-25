package airport

import java.time.Instant

import puredomain.*

final case class FlightNumber(value: Int)

final case class Plan(destination: Airport, gate: String, boarding: Instant, isDelayed: Boolean = false) {
  def weatherCheck: Instant        = boarding.minusMillis(Plan.WeatherNotice.millis)
  def gateCloses: Instant          = boarding + Plan.BoardingTime
  def departure: Instant           = gateCloses + Plan.TaxiTime
  def isDue(now: Instant): Boolean = !now.isBefore(boarding)
  def boardAt(now: Instant): Plan  = copy(boarding = now)
  def delay: Plan                  = copy(boarding = boarding + Plan.Delay, isDelayed = true)
}

object Plan {
  val BookingTime   = 2.minutes
  val WeatherNotice = 1.minute
  val Delay         = 1.minute
  val BoardingTime  = 40.seconds
  val TaxiTime      = 10.seconds
}

enum Status {
  case OnTime
  case Delayed
  case Boarding
  case GateClosed
  case Departed
  case Cancelled

  def isOpen: Boolean = this == OnTime || this == Delayed
}
