package app

import java.time.Instant

import puredomain.*

object Stopwatch extends Aggregate[String, Unit] {
  final case class State(start: Instant, end: Instant)

  enum Command[+E, +A] {
    case Measure extends Command[Nothing, State]
  }

  def initial: State = State(Instant.EPOCH, Instant.EPOCH)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Measure =>
      set(State(now, now))
      state
  }

  def last(id: Id): Query[Nothing, State] = query(id)(state)
}

val Stopwatches = Model(Stopwatch)
