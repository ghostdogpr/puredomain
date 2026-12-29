package airport

import puredomain.*

object Departures extends View[AirportCode, Departures.Board] {
  import Flight.Event.*

  final case class Board(rows: Map[FlightNumber, Row]) {
    def add(flight: FlightNumber, row: Row): Board               = Board(latest(rows.updated(flight, row)))
    def record(flight: FlightNumber, event: Flight.Event): Board = Board(rows.updatedWith(flight)(_.map(_.record(event))))

    private def latest(rows: Map[FlightNumber, Row]): Map[FlightNumber, Row] = rows.toVector.sortBy(_._1.value).takeRight(MaxRows).toMap
  }

  final case class Row(plan: Plan, status: Status, free: Int, weather: Option[Conditions]) {
    def record(event: Flight.Event): Row = event match {
      case Booked(free)                                                => copy(free = free)
      case GivenUp(free, _)                                            => copy(free = free)
      case WeatherReported(conditions)                                 => copy(weather = Some(conditions))
      case Delayed(plan, conditions, _)                                => copy(plan = plan, status = Status.Delayed, weather = Some(conditions))
      case Cancelled(conditions, _)                                    => copy(status = Status.Cancelled, weather = Some(conditions))
      case BoardingStarted(plan, _)                                    => copy(plan = plan, status = Status.Boarding)
      case GateClosed(free, _, _)                                      => copy(status = Status.GateClosed, free = free)
      case Departed                                                    => copy(status = Status.Departed)
      case Announced(_, _) | WeatherRequested(_) | CalledToBoard(_, _) => this
    }
  }

  val MaxRows = 12

  def initial = Board(Map.empty)

  val on = from(Flight) {
    case (flight, Announced(plan, free)) => update(Airport.Hub.code)(_.add(flight, Row(plan, Status.OnTime, free, None)))
    case (flight, event)                 => update(Airport.Hub.code)(_.record(flight, event))
  }
}
