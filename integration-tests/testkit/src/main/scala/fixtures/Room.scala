package fixtures

import crucible.*

final case class Guest(name: String)

/**
  * A hotel room, booked by the guest who sends Book. It deliberately lets a guest book a room that another guest
  * booked.
  */
object Room extends Aggregate[Int, Guest] {
  final case class State(guest: Option[String]) {
    def bookedBy(name: String): State = State(Some(name))
  }

  enum Command[+E, +A] {
    case Book extends Command[Nothing, Unit]
  }

  def initial: State = State(None)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Book => update(_.bookedBy(context.name))
  }

  override val invariants = List(
    stepInvariant("a booked room keeps its guest") { case Step(State(Some(guest)), _, after, _) => after.guest.contains(guest) }
  )
}

val Hotel = Model[Guest](Room)
