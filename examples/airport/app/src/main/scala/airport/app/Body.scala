package airport.app

import java.time.{Instant, ZoneId}
import java.time.format.DateTimeFormatter

import airport.*
import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, ConfiguredJsonValueCodec, JsonCodecMaker}
import sttp.tapir.Schema

object Body {
  final case class Departure(
    flight: Int,
    destination: Airport,
    gate: String,
    status: Status,
    boarding: Instant,
    gateCloses: Instant,
    departure: Instant,
    free: Int,
    weather: Option[Conditions]
  )
  final case class Board(now: Instant, hub: Airport, departures: Vector[Departure])

  final case class SeatState(row: Int, letter: String, isFree: Boolean)
  final case class Flight(flight: Int, status: Status, seats: Vector[SeatState], booking: Option[airport.Flight.Booking])

  final case class Notification(id: String, flight: Int, kind: String, text: String) derives ConfiguredJsonValueCodec
  final case class Failure(error: String) derives ConfiguredJsonValueCodec

  given seat: JsonValueCodec[Seat]                          = JsonCodecMaker.make
  given sky: JsonValueCodec[Sky]                            = JsonCodecMaker.makeWithoutDiscriminator
  given status: JsonValueCodec[Status]                      = JsonCodecMaker.makeWithoutDiscriminator
  given board: JsonValueCodec[Board]                        = JsonCodecMaker.make(CodecMakerConfig.withInlineOneValueClasses(true).withTransientEmpty(false))
  given flight: JsonValueCodec[Flight]                      = JsonCodecMaker.make(CodecMakerConfig.withDiscriminatorFieldName(Some("state")))
  given notifications: JsonValueCodec[Vector[Notification]] = JsonCodecMaker.make

  def board(board: Departures.Board): Board =
    Board(Instant.now(), Airport.Hub, board.rows.toVector.sortBy(_._1.value).map((flight, row) => departure(flight, row)))

  private def departure(flight: FlightNumber, row: Departures.Row): Departure =
    Departure(
      flight.value,
      row.plan.destination,
      row.plan.gate,
      row.status,
      row.plan.boarding,
      row.plan.gateCloses,
      row.plan.departure,
      row.free,
      row.weather
    )

  def flight(flight: FlightNumber, summary: airport.Flight.Summary): Flight =
    Flight(flight.value, summary.status, summary.seats.map(seat => SeatState(seat.row, seat.letter, summary.free.contains(seat))), summary.booking)

  def notification(message: Message): Notification =
    Notification(message.id, message.flight.value, message.notice.productPrefix, text(message.notice))

  private def text(notice: Notice): String = notice match {
    case Notice.Delay(boarding, conditions) => s"Gusts of ${conditions.gusts} km/h at your destination. Boarding is now at ${clock.format(boarding)}."
    case Notice.Cancellation(conditions)    => s"Cancelled: ${storm(conditions)} at your destination."
    case Notice.Boarding(gate)              => s"Boarding now at gate $gate."
    case Notice.SeatFromStandby(seat)       => s"Seat ${name(seat)} is yours, from the standby list."
    case Notice.SeatLost                    => "The gate closed without you, and you lost your seat."
  }

  private def storm(conditions: Conditions): String =
    if (conditions.sky == Sky.Thunder) "a thunderstorm" else s"a storm with gusts of ${conditions.gusts} km/h"

  def name(seat: Seat): String = s"${seat.row}${seat.letter}"

  private val clock = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.of("Europe/Lisbon"))

  // Tapir documents bodies with their schemas, and this API has no documentation.
  given [A] => Schema[A] = Schema.any
}
