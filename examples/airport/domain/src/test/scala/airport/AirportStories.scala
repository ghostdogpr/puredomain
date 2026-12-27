package airport

import scala.collection.mutable

import puredomain.*
import puredomain.testkit.*

final class FakeWeather(var conditions: Conditions = Conditions(Sky.Clear, 18, 10)) extends Weather {
  var isDown = false
  var calls  = 0

  def at(airport: Airport): Conditions = {
    calls += 1
    if (isDown) throw new IllegalStateException("the weather service is down") else conditions
  }
}

final class FakeNotifications extends Notifications {
  private val deliveries = mutable.LinkedHashMap.empty[String, (Passenger, Notice)]
  var unreachable        = Set.empty[Passenger]
  var calls              = 0

  def push(to: Passenger, flight: FlightNumber, notice: Notice)(using call: CallKey): Unit = {
    calls += 1
    if (unreachable(to)) throw new IllegalStateException(s"${to.name} can't be reached")
    deliveries.getOrElseUpdate(call(to.name).key, (to, notice)): Unit
  }

  def to(passenger: Passenger): List[Notice] = deliveries.values.collect { case (`passenger`, notice) => notice }.toList
}

class AirportStories extends munit.FunSuite {
  import Flight.Booking.*
  import Flight.Command.*
  import Flight.Error.*

  private val ann       = Passenger("ann")
  private val bob       = Passenger("bob")
  private val cho       = Passenger("cho")
  private val dan       = Passenger("dan")
  private val flight    = FlightNumber(7)
  private val window    = Seat(1, "A")
  private val aisle     = Seat(1, "B")
  private val reykjavik = Airport(AirportCode("KEF"), "Reykjavik", 63.99, -22.61)

  // Flight 7 has two seats and boards after two minutes.
  final private class Story(val weather: FakeWeather = FakeWeather(), val notifications: FakeNotifications = FakeNotifications()) {
    val airport = TestRuntime(BlackbirdAir, weather, notifications)
    val plan    = Plan(reykjavik, "B4", airport.now + 2.minutes)
    assertEquals(tell(Announce(plan, Vector(window, aisle))), Right(()))

    def tell(command: Flight.Command, user: User = Tower) = airport.send(Flight(flight, command), user)
    def summary(user: User = Tower)                       = airport.query(Flight.summary(flight), user)
    def booking(passenger: Passenger)                     = summary(passenger).toOption.flatMap(_.booking)
    def status                                            = summary().map(_.status)
    def row                                               = airport.read(Departures(Airport.Hub.code)).rows.get(flight)
  }

  test("ann and bob want the last seat, so bob waits for one, and gets it when ann changes her mind") {
    val story = Story()
    import story.*
    assertEquals(tell(Book(window), cho), Right(()))
    assertEquals(tell(JoinStandby, bob), Left(SeatsLeft))
    assertEquals(tell(Book(aisle), ann), Right(()))
    assertEquals(tell(Book(aisle), bob), Left(SeatTaken))
    assertEquals(tell(JoinStandby, bob), Right(()))
    assertEquals(tell(JoinStandby, dan), Right(()))
    assertEquals((booking(bob), booking(dan)), (Some(Standby(1)), Some(Standby(2))))

    assertEquals(tell(GiveUp, ann), Right(()))
    assertEquals((booking(ann), booking(bob), booking(dan)), (None, Some(Reservation(aisle)), Some(Standby(1))))
    assertEquals(notifications.to(bob), List(Notice.SeatFromStandby(aisle)))
    assertEquals(row.map(_.free), Some(0))
  }

  test("a passenger has one booking on a flight, for a seat that the aircraft has, and can give it up until they board") {
    val story = Story()
    import story.*
    assertEquals(tell(Book(Seat(99, "A")), ann), Left(NoSuchSeat))
    assertEquals(tell(GiveUp, ann), Left(NoBooking))
    assertEquals(tell(Book(window), ann), Right(()))
    assertEquals(tell(Book(aisle), ann), Left(AlreadyBooked))
    assertEquals(tell(Board, ann).isLeft, true)
    assertEquals(row.map(_.free), Some(1))

    airport.advance(2.minutes)
    assertEquals(tell(Board, bob), Left(NoSeat))
    assertEquals(tell(Board, ann), Right(()))
    assertEquals(booking(ann), Some(Aboard(window)))
    assertEquals(tell(GiveUp, ann), Left(AlreadyAboard))
  }

  test("bob doesn't show up, so the gate gives his seat to cho, who flies with ann, and dan stays behind") {
    val story = Story()
    import story.*
    tell(Book(window), ann)
    tell(Book(aisle), bob)
    tell(JoinStandby, cho)
    tell(JoinStandby, dan)
    airport.advance(2.minutes)
    assertEquals(status, Right(Status.Boarding))
    assertEquals(tell(Board, ann), Right(()))

    airport.advance(Plan.BoardingTime)
    assertEquals(status, Right(Status.GateClosed))
    assertEquals(tell(Board, bob).isLeft, true)
    assertEquals(List(ann, bob, cho, dan).map(booking), List(Some(Aboard(window)), Some(NoShow), Some(Aboard(aisle)), Some(Standby(1))))
    assertEquals(notifications.to(ann), List(Notice.Boarding("B4")))
    assertEquals(notifications.to(bob), List(Notice.Boarding("B4"), Notice.SeatLost))
    assertEquals(notifications.to(cho), List(Notice.SeatFromStandby(aisle)))

    airport.advance(Plan.TaxiTime)
    assertEquals(status, Right(Status.Departed))
    assertEquals(row.map(_.status), Some(Status.Departed))
  }

  test("ann gives up her seat during boarding, so bob gets it, is called to the gate and boards") {
    val story = Story()
    import story.*
    tell(Book(window), ann)
    tell(Book(aisle), cho)
    tell(JoinStandby, bob)
    airport.advance(2.minutes)
    assertEquals(notifications.to(bob), Nil)

    assertEquals(tell(GiveUp, ann), Right(()))
    assertEquals(notifications.to(bob), List(Notice.SeatFromStandby(window), Notice.Boarding("B4")))
    assertEquals(notifications.to(cho), List(Notice.Boarding("B4")))
    assertEquals(tell(Board, bob), Right(()))
    assertEquals(booking(bob), Some(Aboard(window)))
  }

  test("a storm in Reykjavik cancels the flight, ann and bob are told, and it never boards") {
    val storm = Conditions(Sky.Snow, -4, Conditions.StormGusts)
    val story = Story(FakeWeather(storm))
    import story.*
    tell(Book(window), ann)
    tell(Book(aisle), cho)
    tell(JoinStandby, bob)
    assertEquals(row.map(_.weather), Some(None))

    airport.advance(1.minute)
    assertEquals(row.map(row => (row.status, row.weather)), Some((Status.Cancelled, Some(storm))))
    assertEquals(List(ann, bob).map(notifications.to), List(List(Notice.Cancellation(storm)), List(Notice.Cancellation(storm))))

    airport.advance(10.minutes)
    assertEquals(status, Right(Status.Cancelled))
  }

  test("strong gusts delay the flight by a minute, so it doesn't board at the time of its first deadline") {
    val gusts   = Conditions(Sky.Cloudy, 6, Conditions.StrongGusts)
    val story   = Story(FakeWeather(gusts))
    import story.*
    val delayed = plan.boarding + Plan.Delay
    tell(Book(window), ann)
    airport.advance(1.minute)
    assertEquals(notifications.to(ann), List(Notice.Delay(delayed, gusts)))
    assertEquals(tell(ReportWeather(gusts)), Right(()))
    assertEquals(row.map(_.plan.boarding), Some(delayed))

    airport.advance(1.minute)
    assertEquals(airport.now, plan.boarding)
    assertEquals(status, Right(Status.Delayed))
    assertEquals(tell(StartBoarding), Left(TooEarly))
    assertEquals(tell(Book(aisle), bob), Right(()))

    airport.advance(1.minute)
    assertEquals(status, Right(Status.Boarding))
    assertEquals(notifications.to(ann), List(Notice.Delay(delayed, gusts), Notice.Boarding("B4")))
  }

  test("the flight leaves on time when the weather service is down, and its next attempt gets the weather when the service is soon back") {
    val story = Story()
    import story.*
    weather.isDown = true
    airport.advance(2.minutes)
    assertEquals(weather.calls, 3)
    assertEquals(row.map(row => (row.status, row.weather)), Some((Status.Boarding, None)))
    assertEquals(airport.deadLetters, Nil)

    val next = Story()
    next.weather.isDown = true
    next.airport.advance(1.minute)
    next.weather.isDown = false
    next.airport.advance(1.second)
    assertEquals(next.row.flatMap(_.weather), Some(next.weather.conditions))
  }

  test("bob can't be reached at first, so the airport tells everybody again, and ann still gets a single notice") {
    val story = Story()
    import story.*
    tell(Book(window), ann)
    tell(Book(aisle), bob)
    notifications.unreachable = Set(bob)
    airport.advance(2.minutes)
    assertEquals((notifications.to(ann), notifications.to(bob)), (List(Notice.Boarding("B4")), Nil))

    notifications.unreachable = Set.empty
    airport.advance(1.second)
    assertEquals((notifications.to(ann), notifications.to(bob)), (List(Notice.Boarding("B4")), List(Notice.Boarding("B4"))))
    assertEquals(notifications.calls, 4)
  }

  test("only the tower runs a flight, and it books no seat") {
    val story = Story()
    import story.*
    assertEquals(tell(ReportWeather(Conditions(Sky.Thunder, 20, 90)), ann), Left(TowerOnly))
    assertEquals(tell(StartBoarding, ann), Left(TowerOnly))
    assertEquals(tell(Book(window)), Left(PassengersOnly))
  }

  test("the schedule adds a flight every 30 seconds, even when it is started twice, and the board shows the latest dozen") {
    val airport = TestRuntime(BlackbirdAir, FakeWeather(), FakeNotifications())
    def rows    = airport.read(Departures(Airport.Hub.code)).rows
    airport.send(Schedule(Airport.Hub.code, Schedule.Command.Start))
    assertEquals(rows.keySet, (100 to 103).map(FlightNumber(_)).toSet)
    airport.advance(10.seconds)
    airport.send(Schedule(Airport.Hub.code, Schedule.Command.Start))
    airport.advance(20.seconds)
    assertEquals(rows.keySet, (100 to 104).map(FlightNumber(_)).toSet)
    assertEquals(rows.get(FlightNumber(100)).map(_.status), Some(Status.Boarding))

    airport.advance(10.minutes)
    airport.advance(10.seconds)
    assertEquals(rows.keySet, (113 to 124).map(FlightNumber(_)).toSet)
    assertEquals(
      rows.values.groupMapReduce(_.status)(_ => 1)(_ + _),
      Map(Status.OnTime -> 4, Status.Boarding -> 1, Status.GateClosed -> 1, Status.Departed -> 6)
    )
    assertEquals(airport.deadLetters, Nil)
  }
}
