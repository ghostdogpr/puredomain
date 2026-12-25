package airport.app

import java.time.{Duration, Instant}

import scala.annotation.tailrec
import scala.concurrent.duration.*
import scala.util.Random

import airport.*
import airport.Flight.Command.{Board, Book, GiveUp, JoinStandby}
import ox.{forever, forkDiscard, sleep, Ox}

import puredomain.runtime.{Abort, Runtime, StoreFailure}

// Simulated travellers, so that the airport lives when nobody is on the page. They only do what a visitor can do.
object Travellers {
  def arrive(airport: Runtime[BlackbirdAir])(using Ox): Unit = forkDiscard {
    var known = Set.empty[FlightNumber]
    forever {
      val flights = insist(airport.read(Departures(Airport.Hub.code))).rows.keySet
      (flights -- known).foreach(flight => forkDiscard(new Group(airport, flight).travel()))
      known = flights
      sleep(1.second)
    }
  }

  // The database can be away for a while, and the travellers wait for it.
  @tailrec private def insist[A](call: => A): A =
    try call
    catch {
      case _: StoreFailure => sleep(1.second); insist(call)
    }

  // A flight has the same travellers when the server starts again.
  final private class Group(airport: Runtime[BlackbirdAir], flight: FlightNumber) {
    private val random     = new Random(flight.value)
    private val size       = if (flight.value % 4 == 1) Seat.all.size + 3 else 16 + random.nextInt(18)
    private val travellers = Vector.tabulate(size)(n => Passenger(s"Traveller ${n + 1} of flight ${flight.value}"))

    def travel(): Unit = {
      travellers.zipWithIndex.foreach { (traveller, n) =>
        summary.filter(_.status.isOpen).foreach { flight =>
          pause(flight.plan.boarding, size - n)
          tell(random.shuffle(flight.free).headOption.fold(JoinStandby)(Book(_)), traveller)
          if (random.nextInt(12) == 0) tell(GiveUp, travellers(random.nextInt(n + 1)))
        }
      }
      waitForBoarding().foreach { flight =>
        val present = random.shuffle(travellers).drop(size / 10)
        present.zipWithIndex.foreach { (traveller, n) =>
          pause(flight.plan.gateCloses, present.size - n)
          tell(Board, traveller)
        }
      }
    }

    @tailrec private def waitForBoarding(): Option[Flight.Summary] = summary match {
      case Some(flight) if flight.status.isOpen => sleep(500.millis); waitForBoarding()
      case other                                => other.filter(_.status == Status.Boarding)
    }

    private def summary: Option[Flight.Summary] = insist(Abort(airport.query(Flight.summary(flight), Tower))).toOption

    // A rejection is fine: a seat can be taken in the meantime.
    private def tell(command: Flight.Command, traveller: Passenger): Unit =
      insist(Abort(airport.send(Flight(flight, command), traveller))): Unit

    // Spreads what is left to do over the time until `end`.
    private def pause(end: Instant, left: Int): Unit = {
      val time = Duration.between(Instant.now(), end).toMillis.max(0)
      sleep((time * random.nextDouble() * 2 / (left + 4)).toLong.millis)
    }
  }
}
