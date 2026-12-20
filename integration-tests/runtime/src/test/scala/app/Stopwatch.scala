package app

import java.time.Instant

import crucible.*

/**
  * Keeps the time that it reads at the start and at the end of a decision, during which the clock moves.
  */
object Stopwatch extends Aggregate[String, Unit] {
  final case class State(start: Instant, end: Instant)

  enum Command[+E, +A] {
    case Measure extends Command[Nothing, State]
  }

  def initial: State = State(Instant.EPOCH, Instant.EPOCH)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Measure =>
      val start = now
      while (System.currentTimeMillis() <= start.toEpochMilli) ()
      set(State(start, now))
      state
  }

  def last(id: Id): Query[Nothing, State] = query(id)(state)
}

val Stopwatches = Model(Stopwatch)
