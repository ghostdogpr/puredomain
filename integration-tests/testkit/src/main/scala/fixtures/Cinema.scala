package fixtures

import crucible.*

trait Payments {
  def charge(booking: String)(using CallKey): Answer
}

enum Answer {
  case Accepted(payment: String)
  case Refused(reason: String)
}

object Payments extends Capability[Payments]

trait Mail {
  def write(to: String, text: String)(using CallKey): Unit
}

object Mail extends Capability[Mail]

/**
  * A seat, which one booking holds at a time. Its rule deliberately throws when a seat that isn't held is released.
  */
object Seat extends Aggregate[Int, Unit] {
  final case class State(booking: Option[String]) {
    def hold(booking: String): State = State(Some(booking))
    def release: State               = State(None)
  }

  final case class Taken(by: String)

  enum Event {
    case Held(booking: String)
  }

  enum Command[+E, +A] {
    case Hold(booking: String) extends Command[Taken, Unit]
    case Release               extends Command[Nothing, Unit]
  }

  def initial: State = State(None)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Hold(booking) =>
      state.booking.foreach(by => fail(Taken(by)))
      update(_.hold(booking))
      emit(Event.Held(booking))
    case Command.Release       => update(_.release)
  }

  override val invariants = List(
    onCommand("only a held seat is released") { case Command.Release => before.booking.get.nonEmpty }
  )
}

/**
  * A booking of a seat, which expires when nothing confirms or refuses it within 10 minutes.
  */
object Booking extends StateMachine[String, Unit] {
  enum State {
    case New
    case Requested(seat: Int)
    case Confirmed(payment: String)
    case Refused(reason: String)
  }

  enum Event {
    case Requested(seat: Int)
    case Confirmed
  }

  enum Command {
    case Request(seat: Int)
    case Confirm(payment: String)
    case Refuse(reason: String)
    case Expire
  }

  import Command.*
  import State.*

  val machine = states(New) {
    case New          => {
      case Request(seat) =>
        emit(Event.Requested(seat))
        schedule(10.minutes)(Expire)
        Requested(seat)
    }
    case Requested(_) => {
      case Confirm(payment) =>
        emit(Event.Confirmed)
        Confirmed(payment)
      case Refuse(reason)   => Refused(reason)
      case Expire           => Refused("expired")
    }
  }
}

/**
  * Holds the seat of each booking, charges it once its seat is held, and writes to whom it is confirmed.
  */
object BoxOffice extends Policy[(Payments, Mail)] {
  val on = from(Booking) {
    case (booking, Booking.Event.Requested(seat)) =>
      send(Seat(seat, Seat.Command.Hold(booking))) match {
        case Left(Seat.Taken(by)) => send(Booking(booking, Booking.Command.Refuse(s"$by has the seat")))
        case Right(_)             => ()
      }
    case (booking, Booking.Event.Confirmed)       => Mail.write(booking, "confirmed")
  } orElse from(Seat) {
    case (seat, Seat.Event.Held(booking)) =>
      Payments.charge(booking) match {
        case Answer.Accepted(payment) => send(Booking(booking, Booking.Command.Confirm(payment)))
        case Answer.Refused(reason)   =>
          send(Seat(seat, Seat.Command.Release))
          send(Booking(booking, Booking.Command.Refuse(reason)))
      }
  }
}

val Cinema = Model[Unit](Seat, Booking)(BoxOffice)
