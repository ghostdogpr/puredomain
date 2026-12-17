package app

import java.io.Serializable

import crucible.*

/**
  * An aggregate that keeps any value, such as one that can't be encoded, or one that is equal to the last but shown differently.
  */
object Cell extends Aggregate[String, Unit] {
  final case class State(value: Serializable) {
    def set(value: Serializable): State = copy(value)
  }

  enum Command[+E, +A] {
    case Set(value: Serializable) extends Command[Nothing, Unit]
  }

  def initial: State = State("empty")

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Set(value) => update(_.set(value))
  }

  def shown(id: Id): Query[Nothing, String] = query(id)(state.value.toString)
}

/**
  * A value that can be encoded, and not decoded.
  */
final case class Unreadable() {
  private def readResolve(): Any = throw new IllegalStateException("unreadable")
}

val Cells = Model[Unit](Cell)
