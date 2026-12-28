package airport.app

import scala.annotation.tailrec
import scala.concurrent.duration.*

import airport.*
import com.github.plokhotnyuk.jsoniter_scala.core.writeToString
import ox.{par, supervised}
import sttp.client4.*
import sttp.model.{Method, Uri}
import sttp.model.Method.{DELETE, GET, POST}

import puredomain.runtime.Store

class AirportAppSpec extends munit.FunSuite {
  private val http = DefaultSyncBackend()

  final private class Client(port: Int) {
    def get(path: String, passenger: String = "ann"): (Int, String)                                        = call(GET, path, passenger, "")
    def post(path: String, body: String, passenger: String = "ann", key: String = newKey()): (Int, String) = call(POST, path, passenger, body, key)
    def delete(path: String, passenger: String = "ann"): (Int, String)                                     = call(DELETE, path, passenger, "", newKey())

    private def newKey() = java.util.UUID.randomUUID().toString

    private def call(method: Method, path: String, passenger: String, body: String, key: String = "none"): (Int, String) = {
      val response = basicRequest
        .method(method, Uri.unsafeParse(s"http://localhost:$port/api$path"))
        .headers(Map("Passenger" -> passenger, "Idempotency-Key" -> key))
        .body(body)
        .response(asStringAlways)
        .readTimeout(10.seconds)
        .send(http)
      (response.code.code, response.body)
    }
  }

  // The policies and the view run in the background, so their effects show a moment after the call.
  @tailrec private def eventually(holds: => Boolean, tries: Int = 500): Unit =
    if (!holds) {
      assert(tries > 0, "it didn't happen in time")
      Thread.sleep(10)
      eventually(holds, tries - 1)
    }

  private def seat(seat: Seat): String = s"""{"row":${seat.row},"letter":"${seat.letter}"}"""

  // Flight 103 boards two minutes after the server starts, which is long enough for a test.
  private def testAirport(name: String)(check: Client => Unit): Unit = test(name) {
    supervised {
      val push    = new PushService
      val airport = AirportApp.open(Store.inMemory(), _ => Conditions(Sky.Clear, 18, 10), push)
      val client  = new Client(AirportApp.serve(airport, push, port = 0).port)
      eventually(client.get("/flights/103")._1 == 200)
      check(client)
    }
  }

  test("a board without flights has an empty list of departures") {
    val board = writeToString(Body.board(Departures.Board(Map.empty)))
    assert(board.endsWith(""""departures":[]}"""), board)
  }

  testAirport("ann finds a flight on the board, books a seat, gives it up, and can't board before the time") { airport =>
    eventually(airport.get("/board")._2.contains(""""flight":103,"destination":{"code":"ORD","city":"Chicago""""))
    val (status, flight) = airport.post("/flights/103/booking", """{"row":4,"letter":"C"}""", key = "book-4C")
    assertEquals(status, 200)
    assert(flight.contains(""""booking":{"state":"Reservation","seat":{"row":4,"letter":"C"}}"""), flight)
    assertEquals(airport.post("/flights/103/booking", """{"row":4,"letter":"C"}""", key = "book-4C"), (200, flight))
    assertEquals(
      airport.post("/flights/103/booking", """{"row":5,"letter":"C"}""", key = "book-4C"),
      (422, """{"error":"The idempotency key book-4C was used for another request."}""")
    )
    eventually(airport.get("/board")._2.contains(""""free":39"""))

    assertEquals(airport.post("/flights/103/boarding", ""), (409, """{"error":"Boarding hasn't started yet."}"""))
    assertEquals(airport.post("/flights/103/standby", "", "bob"), (409, """{"error":"There are still free seats. Pick one."}"""))
    assertEquals(airport.post("/flights/103/booking", """{"row":99,"letter":"C"}""", "bob"), (404, """{"error":"This aircraft has no such seat."}"""))
    assertEquals(airport.get("/flights/999"), (404, """{"error":"There is no flight 999."}"""))

    val seen = airport.get("/flights/103", "bob")._2
    assert(seen.contains("""{"row":4,"letter":"C","isFree":false}"""), seen)
    assert(!seen.contains("ann") && !seen.contains("booking"), seen)
    assertEquals(airport.delete("/flights/103/booking")._1, 200)
    assertEquals(airport.delete("/flights/103/booking"), (409, """{"error":"You have no booking on this flight."}"""))
  }

  testAirport("ann and bob ask for the last seat at the same moment, one of them gets it, and the other one when the first gives it up") { airport =>
    val last            = Seat(10, "D")
    Seat.all.filter(_ != last).foreach(free => airport.post("/flights/103/booking", seat(free), s"passenger in ${Body.name(free)}"))
    val (toAnn, toBob)  = par(airport.post("/flights/103/booking", seat(last), "ann"), airport.post("/flights/103/booking", seat(last), "bob"))
    val (winner, loser) = if (toAnn._1 == 200) ("ann", "bob") else ("bob", "ann")
    assertEquals(Set(toAnn._1, toBob._1), Set(200, 409))
    assertEquals(
      airport.post("/flights/103/booking", seat(last), loser),
      (409, """{"error":"Somebody took this seat a moment ago. Pick another one."}""")
    )

    assert(airport.post("/flights/103/standby", "", loser)._2.contains(""""booking":{"state":"Standby","place":1}"""))
    airport.delete("/flights/103/booking", winner)
    assert(airport.get("/flights/103", loser)._2.contains(""""booking":{"state":"Reservation","seat":{"row":10,"letter":"D"}}"""))
    eventually(
      airport.get("/notifications", loser)._2.contains(""""flight":103,"kind":"SeatFromStandby","text":"Seat 10D is yours, from the standby list."""")
    )
    assertEquals(airport.get("/notifications", winner), (200, "[]"))
  }
}
