package airport

import java.time.Instant

import puredomain.testkit.*

class AirportRules extends munit.FunSuite {
  test("the airport follows its rules in the states that the sample commands reach") {
    BlackbirdAir.check()
  }

  test("four passengers never get in each other's way on a flight with two seats") {
    // One plan is enough, since the search would go through the same bookings again for each other plan.
    given Sample[Plan]         = Sample(Plan(Airport.Hub, "B4", Instant.EPOCH))
    given Sample[Passenger]    = Sample(Passenger("ann"), Passenger("bob"), Passenger("cho"), Passenger("dan"))
    given Sample[Vector[Seat]] = Sample(Vector(Seat(1, "A"), Seat(1, "B")))
    given Sample[Seat]         = Sample(Seat(1, "A"), Seat(1, "B"))
    Flight.check()
  }
}
