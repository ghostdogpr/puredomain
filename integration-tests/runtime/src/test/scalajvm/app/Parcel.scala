package app

import crucible.*

trait Carrier {
  def ship(parcel: String)(using CallKey): Unit
}

object Carrier extends Capability[Carrier]

trait Mailbox {
  def write(parcel: String)(using CallKey): Unit
}

object Mailbox extends Capability[Mailbox]

/**
  * A parcel whose events go to a view and to two policies, and which schedules a command.
  */
object Parcel extends Aggregate[String, Unit] {
  final case class State(isLate: Boolean)

  enum Event {
    case Sent, Delayed
  }

  enum Command[+E, +A] {
    case Send(deadline: Duration) extends Command[Nothing, Unit]
    case Delay                    extends Command[Nothing, Unit]
  }

  def initial: State = State(false)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Send(deadline) =>
      schedule(deadline)(Command.Delay)
      emit(Event.Sent)
    case Command.Delay          => emit(Event.Delayed)
  }
}

object Tracking extends View[String, List[String]] {
  def initial = Nil

  val on = from(Parcel) { case (id, event) => at(id)(_ :+ event.toString) }
}

object Shipping extends Policy[Carrier] {
  val on = from(Parcel) { case (id, Parcel.Event.Sent) => Carrier.ship(id) }
}

object Letters extends Policy[Mailbox] {
  val on = from(Parcel) { case (id, _) => Mailbox.write(id) }
}

val Parcels = Model[Unit](Parcel)(Tracking, Shipping, Letters)
