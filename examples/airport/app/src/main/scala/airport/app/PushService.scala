package airport.app

import airport.*

import puredomain.CallKey

final case class Message(id: String, to: Passenger, flight: FlightNumber, notice: Notice)

// A fake push service, in memory. It delivers once for a key, as a real one does, and keeps the latest messages.
final class PushService extends Notifications {
  @volatile private var messages = Vector.empty[Message]

  def push(to: Passenger, flight: FlightNumber, notice: Notice)(using call: CallKey): Unit = synchronized {
    val id = call(to.name).key
    if (!messages.exists(_.id == id)) messages = (messages :+ Message(id, to, flight, notice)).takeRight(MaxMessages)
  }

  def inbox(passenger: Passenger): Vector[Message] = messages.filter(_.to == passenger)

  private val MaxMessages = 2_000
}
