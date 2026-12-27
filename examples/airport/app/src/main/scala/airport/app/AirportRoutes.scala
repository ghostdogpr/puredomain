package airport.app

import airport.*
import sttp.model.StatusCode
import sttp.shared.Identity
import sttp.tapir.*
import sttp.tapir.server.ServerEndpoint

import puredomain.runtime.*

object AirportRoutes {
  import Endpoints.{explain, Rejection}

  def apply(airport: Runtime[BlackbirdAir], push: PushService): List[ServerEndpoint[Any, Identity]] = {
    def summary(flight: FlightNumber, passenger: Passenger)(using Abort[Rejection]): Body.Flight =
      Body.flight(flight, airport.query(Flight.summary(flight), passenger))

    def tell(flight: FlightNumber, command: Flight.Command, passenger: Passenger, key: String)(using Abort[Rejection]): Body.Flight = {
      airport.send(Flight(flight, command), passenger, id = key)
      summary(flight, passenger)
    }

    List(
      Endpoints.board.answer(_ => Body.board(airport.read(Departures(Airport.Hub.code)))),
      Endpoints.notifications.answer(passenger => push.inbox(passenger).map(Body.notification)),
      Endpoints.flight.answer((flight, passenger) => summary(flight, passenger)),
      Endpoints.book.answer((flight, passenger, key, seat) => tell(flight, Flight.Command.Book(seat), passenger, key)),
      Endpoints.joinStandby.answer((flight, passenger, key) => tell(flight, Flight.Command.JoinStandby, passenger, key)),
      Endpoints.giveUp.answer((flight, passenger, key) => tell(flight, Flight.Command.GiveUp, passenger, key)),
      Endpoints.boardFlight.answer((flight, passenger, key) => tell(flight, Flight.Command.Board, passenger, key))
    )
  }

  extension [I, O](endpoint: PublicEndpoint[I, (StatusCode, String), O, Any]) {
    private def answer(logic: I => Abort[Rejection] ?=> O): ServerEndpoint[Any, Identity] =
      endpoint.handle { input =>
        try Abort[Rejection, O](logic(input)).left.map(explain)
        catch { case reuse: IdReuse => Left(explain(reuse)) }
      }
  }
}
