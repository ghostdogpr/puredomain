package airport

import puredomain.*

object Schedule extends Aggregate[AirportCode, Unit] {
  final case class State(flights: Int) {
    def isStarted: Boolean   = flights > 0
    def flight: FlightNumber = FlightNumber(100 + flights)
    def destination: Airport = turn(Airport.destinations)
    def gate: String         = turn(Gates)
    def addFlight: State     = State(flights + 1)

    private def turn[A](all: Vector[A]): A = all(flights % all.size)
  }

  enum Event {
    case Planned(flight: FlightNumber, plan: Plan)
  }

  enum Command[+E, +A] {
    case Start    extends Command[Nothing, Unit]
    case PlanNext extends Command[Nothing, Unit]
  }

  def initial: State = State(0)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Start    =>
      if (!state.isStarted) {
        FirstFlights.foreach(plan)
        schedule(Interval)(Command.PlanNext)
      }
    case Command.PlanNext =>
      plan(Plan.BookingTime)
      schedule(Interval)(Command.PlanNext)
  }

  override val invariants = List(
    onCommand("a schedule that has started doesn't start again") { case Command.Start if before.isStarted => after == before && events.isEmpty },
    onCommand("each flight has its own number") {
      case _ =>
        events.map { case Event.Planned(flight, _) => flight.value } == (before.flight.value until after.flight.value)
    }
  )

  val Interval              = 30.seconds
  val FirstFlights          = List(30.seconds, 60.seconds, 90.seconds, Plan.BookingTime)
  val Gates: Vector[String] = Vector("A1", "B4", "C2", "A7", "D3", "B9", "C6", "D8")

  private def plan(bookingTime: Duration): Decide[Nothing, Unit] = {
    emit(Event.Planned(state.flight, Plan(state.destination, state.gate, now + bookingTime)))
    update(_.addFlight)
  }
}

object Dispatch extends Policy(Flight) {
  val on = from(Schedule) {
    case (_, Schedule.Event.Planned(flight, plan)) =>
      send(Flight(flight, Flight.Command.Announce(plan, Seat.all)), Tower)
  }
}
