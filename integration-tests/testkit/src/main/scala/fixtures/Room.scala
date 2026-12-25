package fixtures

import puredomain.*

final case class Guest(name: String)

// It deliberately lets a guest book a room that another guest has booked.
object Room extends Aggregate[Int, Guest] {
  final case class State(guest: Option[String]) {
    def book(name: String): State = State(Some(name))
  }

  enum Command[+E, +A] {
    case Book extends Command[Nothing, Unit]
  }

  def initial: State = State(None)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Book => update(_.book(context.name))
  }

  override val invariants = List(
    onCommand("a booked room keeps its guest")(_ => before.guest.forall(after.guest.contains))
  )
}

val Hotel = Model(Room)
