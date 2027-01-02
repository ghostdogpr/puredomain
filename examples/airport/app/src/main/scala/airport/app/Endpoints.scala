package airport.app

import airport.*
import airport.Flight.{Error, State}
import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import sttp.model.StatusCode
import sttp.tapir.*
import sttp.tapir.json.jsoniter.jsonBody

import puredomain.runtime.IdReuse

object Endpoints {
  import Body.given

  // Tapir only needs a schema to document a body, and this API has no documentation.
  private def json[A: JsonValueCodec]: EndpointIO.Body[String, A] = jsonBody(using summon, Schema.any)

  val failure: EndpointOutput[String] = json[Body.Failure].map(_.error)(Body.Failure(_))

  // A real airline would find the passenger from a session or a token.
  private val passenger = header[String]("Passenger").map(Passenger(_))(_.name)
  private val key       = header[String]("Idempotency-Key")
  private val number    = path[Int].map(FlightNumber(_))(_.value)
  private val api       = endpoint.in("api").errorOut(statusCode.and(failure))
  private val route     = api.in("flights" / number).in(passenger).out(json[Body.Flight])

  val board         = api.get.in("board").out(json[Body.Board])
  val notifications = api.get.in("notifications").in(passenger).out(json[Vector[Body.Notification]])
  val flight        = route.get
  val book          = route.post.in("booking").in(key).in(json[Seat])
  val giveUp        = route.delete.in("booking").in(key)
  val joinStandby   = route.post.in("standby").in(key)
  val boardFlight   = route.post.in("boarding").in(key)

  type Rejection = Flight.NotAnnounced | Flight.NotAllowed | Flight.Error

  def explain(problem: Rejection | IdReuse): (StatusCode, String) = problem match {
    case Flight.NotAnnounced(flight) => (StatusCode.NotFound, s"There is no flight ${flight.value}.")
    case Error.NoSuchSeat            => (StatusCode.NotFound, "This aircraft has no such seat.")
    case Error.TowerOnly             => (StatusCode.Forbidden, "Only the tower can do this.")
    case Error.PassengersOnly        => (StatusCode.Forbidden, "Only a passenger can do this.")
    case IdReuse(_, _, key)          => (StatusCode.UnprocessableEntity, s"The idempotency key $key was used for another request.")
    case Error.SeatTaken             => (StatusCode.Conflict, "Somebody took this seat a moment ago. Pick another one.")
    case Error.AlreadyBooked         => (StatusCode.Conflict, "You already have a seat on this flight.")
    case Error.AlreadyOnStandby      => (StatusCode.Conflict, "You are already on standby for this flight.")
    case Error.SeatsLeft             => (StatusCode.Conflict, "There are still free seats. Pick one.")
    case Error.NoBooking             => (StatusCode.Conflict, "You have no booking on this flight.")
    case Error.NoSeat                => (StatusCode.Conflict, "You need a seat to board this flight.")
    case Error.AlreadyAboard         => (StatusCode.Conflict, "You are already aboard.")
    case Error.TooEarly              => (StatusCode.Conflict, "It is too early to board this flight.")
    case Flight.NotAllowed(state, _) => (StatusCode.Conflict, tooEarlyOrLate(state))
  }

  private def tooEarlyOrLate(state: State): String = state match {
    case State.Unannounced         => "This flight isn't announced yet."
    case State.Open(_, _)          => "Boarding hasn't started yet."
    case State.Boarding(_, _, _)   => "Boarding has started, so this flight takes no more bookings."
    case State.GateClosed(_, _, _) => "The gate is closed."
    case State.Departed(_, _, _)   => "This flight has left."
    case State.Cancelled(_, _)     => "This flight is cancelled."
  }
}
