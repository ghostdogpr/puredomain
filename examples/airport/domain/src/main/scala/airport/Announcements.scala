package airport

import java.time.Instant

import puredomain.*

enum Notice {
  case Delay(boarding: Instant, conditions: Conditions)
  case Cancellation(conditions: Conditions)
  case Boarding(gate: String)
  case SeatFromStandby(seat: Seat)
  case SeatLost
}

trait Notifications {
  def push(to: Passenger, flight: FlightNumber, notice: Notice)(using CallKey): Unit
}

object Notifications extends Capability[Notifications]

object Announcements extends Policy(Notifications) {
  val on = from(Flight) {
    case (flight, Flight.Event.Delayed(plan, conditions, passengers)) => tell(passengers, flight, Notice.Delay(plan.boarding, conditions))
    case (flight, Flight.Event.Cancelled(conditions, passengers))     => tell(passengers, flight, Notice.Cancellation(conditions))
    case (flight, Flight.Event.BoardingStarted(plan, passengers))     => tell(passengers, flight, Notice.Boarding(plan.gate))
    case (flight, Flight.Event.GivenUp(_, promoted))                  => tellSeats(promoted, flight)
    case (flight, Flight.Event.CalledToBoard(gate, passengers))       => tell(passengers, flight, Notice.Boarding(gate))
    case (flight, Flight.Event.GateClosed(_, missed, promoted))       =>
      tell(missed, flight, Notice.SeatLost)
      tellSeats(promoted, flight)
  }

  private def tell(passengers: Set[Passenger], flight: FlightNumber, notice: Notice): Handling[Unit] =
    passengers.foreach(passenger => Notifications.push(passenger, flight, notice)(using key(passenger.name)))

  private def tellSeats(seats: Map[Passenger, Seat], flight: FlightNumber): Handling[Unit] =
    seats.foreach((passenger, seat) => tell(Set(passenger), flight, Notice.SeatFromStandby(seat)))
}
