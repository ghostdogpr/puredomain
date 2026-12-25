package airport

import puredomain.*

object Flight extends StateMachine[FlightNumber, User] {
  enum State {
    case Unannounced
    case Open(plan: Plan, cabin: Cabin)
    case Boarding(plan: Plan, cabin: Cabin, aboard: Set[Passenger])
    case GateClosed(plan: Plan, cabin: Cabin, missed: Set[Passenger])
    case Departed(plan: Plan, cabin: Cabin, missed: Set[Passenger])
    case Cancelled(plan: Plan, cabin: Cabin)
  }

  enum Command {
    case Announce(plan: Plan, seats: Vector[Seat])
    case RequestWeather
    case ReportWeather(conditions: Conditions)
    case StartBoarding
    case CloseGate
    case Depart

    case Book(seat: Seat)
    case JoinStandby
    case GiveUp
    case Board
  }

  enum Event {
    case Announced(plan: Plan, free: Int)
    case Booked(free: Int)
    case GivenUp(free: Int, promoted: Map[Passenger, Seat])
    case WeatherRequested(destination: Airport)
    case WeatherReported(conditions: Conditions)
    case Delayed(plan: Plan, conditions: Conditions, passengers: Set[Passenger])
    case Cancelled(conditions: Conditions, passengers: Set[Passenger])
    case BoardingStarted(plan: Plan, passengers: Set[Passenger])
    case CalledToBoard(gate: String, passengers: Set[Passenger])
    case GateClosed(free: Int, missed: Set[Passenger], promoted: Map[Passenger, Seat])
    case Departed
  }

  enum Error {
    case TowerOnly
    case PassengersOnly
    case NoSuchSeat
    case SeatTaken
    case AlreadyBooked
    case AlreadyOnStandby
    case SeatsLeft
    case NoBooking
    case NoSeat
    case AlreadyAboard
    case TooEarly
  }

  enum Booking {
    case Reservation(seat: Seat)
    case Standby(place: Int)
    case Aboard(seat: Seat)
    case NoShow
  }

  final case class Summary(status: Status, plan: Plan, seats: Vector[Seat], free: Vector[Seat], booking: Option[Booking])
  final case class NotAnnounced(flight: FlightNumber)

  import Command.*
  import Error.*
  import State.*

  val machine = states(Unannounced) {
    case Unannounced                     => {
      case Announce(plan, seats) =>
        mustBeTower
        emit(Event.Announced(plan, seats.size))
        schedule(plan.weatherCheck)(RequestWeather)
        schedule(plan.boarding)(StartBoarding)
        Open(plan, Cabin(seats))
    }
    case Open(plan, cabin)               => {
      case Book(seat)                                                         =>
        ensureNot(cabin.isBookedBy(passenger), AlreadyBooked)
        ensure(cabin.seats.contains(seat), NoSuchSeat)
        ensure(cabin.free.contains(seat), SeatTaken)
        val booked = cabin.book(seat, passenger)
        emit(Event.Booked(booked.free.size))
        Open(plan, booked)
      case JoinStandby                                                        =>
        ensureNot(cabin.isBookedBy(passenger), AlreadyBooked)
        ensureNot(cabin.isAwaitedBy(passenger), AlreadyOnStandby)
        ensure(cabin.isFull, SeatsLeft)
        Open(plan, cabin.queue(passenger))
      case GiveUp                                                             =>
        ensure(cabin.passengers.contains(passenger), NoBooking)
        val next = cabin.remove(Set(passenger))
        emit(Event.GivenUp(next.free.size, next.seatedSince(cabin)))
        Open(plan, next)
      case RequestWeather                                                     =>
        mustBeTower
        emit(Event.WeatherRequested(plan.destination))
        state
      case ReportWeather(conditions) if conditions.isStorm                    =>
        mustBeTower
        emit(Event.Cancelled(conditions, cabin.passengers))
        Cancelled(plan, cabin)
      case ReportWeather(conditions) if conditions.isWindy && !plan.isDelayed =>
        mustBeTower
        val delayed = plan.delay
        emit(Event.Delayed(delayed, conditions, cabin.passengers))
        schedule(delayed.boarding)(StartBoarding)
        Open(delayed, cabin)
      case ReportWeather(conditions)                                          =>
        mustBeTower
        emit(Event.WeatherReported(conditions))
        state
      case StartBoarding                                                      =>
        mustBeTower
        ensure(plan.isDue(now), TooEarly)
        val boarding = plan.boardAt(now)
        emit(Event.BoardingStarted(boarding, cabin.bookings.keySet))
        schedule(boarding.gateCloses)(CloseGate)
        Boarding(boarding, cabin, Set.empty)
    }
    case Boarding(plan, cabin, aboard)   => {
      case Board     =>
        ensure(cabin.isBookedBy(passenger), NoSeat)
        ensureNot(aboard.contains(passenger), AlreadyAboard)
        Boarding(plan, cabin, aboard + passenger)
      case GiveUp    =>
        ensure(cabin.passengers.contains(passenger), NoBooking)
        ensureNot(aboard.contains(passenger), AlreadyAboard)
        val next     = cabin.remove(Set(passenger))
        val promoted = next.seatedSince(cabin)
        emit(Event.GivenUp(next.free.size, promoted))
        emit(Event.CalledToBoard(plan.gate, promoted.keySet))
        Boarding(plan, next, aboard)
      case CloseGate =>
        mustBeTower
        val missed = cabin.bookings.keySet -- aboard
        val closed = cabin.remove(missed)
        emit(Event.GateClosed(closed.free.size, missed, closed.seatedSince(cabin)))
        schedule(plan.departure)(Depart)
        GateClosed(plan, closed, missed)
    }
    case GateClosed(plan, cabin, missed) => {
      case Depart =>
        mustBeTower
        emit(Event.Departed)
        Departed(plan, cabin, missed)
    }
  }

  // Inline, so that the diagram only shows the rejection of each rule.
  private inline def mustBeTower: Rule[Error]          = ensure(context == Tower, TowerOnly)
  private inline def passenger: Read[Error, Passenger] = context match {
    case passenger: Passenger => passenger
    case Tower                => fail(PassengersOnly)
  }

  override val invariants = List(
    onCabin("two passengers never have the same seat")(cabin => cabin.bookings.values.toSet.size == cabin.bookings.size),
    onCabin("every booked seat is a seat of the aircraft")(cabin => cabin.bookings.values.forall(cabin.seats.contains)),
    onCabin("nobody has a seat and waits for one")(cabin => !cabin.standby.exists(cabin.isBookedBy)),
    onCabin("nobody waits twice")(cabin => cabin.standby.distinct == cabin.standby),
    onCabin("nobody waits while a seat is free")(cabin => cabin.standby.isEmpty || cabin.isFull),
    onState("only passengers with a seat are aboard") { case Boarding(_, cabin, aboard) => aboard.forall(cabin.isBookedBy) },
    onCommand("the tower runs the flight, and only passengers make bookings") {
      case Book(_) | JoinStandby | GiveUp | Board => context != Tower
      case _                                      => context == Tower
    },
    onCommand("a flight never boards before the time that its passengers know") {
      case StartBoarding =>
        before match {
          case Open(plan, _) => !now.isBefore(plan.boarding)
          case _             => false
        }
    },
    onCommand("whoever is aboard when the gate closes keeps their seat") {
      case CloseGate =>
        (before, after) match {
          case (Boarding(_, cabin, aboard), GateClosed(_, closed, _)) =>
            aboard.forall(passenger => closed.bookings.get(passenger) == cabin.bookings.get(passenger))
          case _                                                      => false
        }
    }
  )

  def summary(flight: Id): Query[NotAnnounced, Summary] = query(flight) {
    state match {
      case Unannounced                     => fail(NotAnnounced(id))
      case Open(plan, cabin)               => summarize(if (plan.isDelayed) Status.Delayed else Status.OnTime, plan, cabin)
      case Boarding(plan, cabin, aboard)   => summarize(Status.Boarding, plan, cabin, aboard)
      case GateClosed(plan, cabin, missed) => summarize(Status.GateClosed, plan, cabin, cabin.bookings.keySet, missed)
      case Departed(plan, cabin, missed)   => summarize(Status.Departed, plan, cabin, cabin.bookings.keySet, missed)
      case Cancelled(plan, cabin)          => summarize(Status.Cancelled, plan, cabin)
    }
  }

  private def summarize(
    status: Status,
    plan: Plan,
    cabin: Cabin,
    aboard: Set[Passenger] = Set.empty,
    missed: Set[Passenger] = Set.empty
  ): Read[NotAnnounced, Summary] = {
    val booking = context match {
      case Tower                => None
      case passenger: Passenger =>
        cabin.bookings
          .get(passenger)
          .map(seat => if (aboard(passenger)) Booking.Aboard(seat) else Booking.Reservation(seat))
          .orElse(Option.when(cabin.isAwaitedBy(passenger))(Booking.Standby(cabin.standby.indexOf(passenger) + 1)))
          .orElse(Option.when(missed(passenger))(Booking.NoShow))
    }
    Summary(status, plan, cabin.seats, cabin.free, booking)
  }

  private def onCabin(name: String)(holds: Cabin -> Boolean) = onState(name) {
    case Open(_, cabin)          => holds(cabin)
    case Boarding(_, cabin, _)   => holds(cabin)
    case GateClosed(_, cabin, _) => holds(cabin)
    case Departed(_, cabin, _)   => holds(cabin)
    case Cancelled(_, cabin)     => holds(cabin)
  }
}
