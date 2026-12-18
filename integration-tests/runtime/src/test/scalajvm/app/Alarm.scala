package app

import crucible.*

/**
  * An alarm that rings after a delay, after a first try that is rejected if it is set `early`.
  */
object Alarm extends Aggregate[String, String] {
  final case class State(tries: Int)

  case object TooEarly

  enum Event {
    case Rang(setBy: String)
  }

  enum Command[+E, +A] {
    case Set(early: Boolean, after: Duration = 0.seconds) extends Command[Nothing, Unit]
    case Early                                            extends Command[TooEarly.type, Unit]
    case Ring                                             extends Command[Nothing, Unit]
  }

  def initial: State = State(0)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Set(early, after) =>
      if (early) schedule(0.seconds)(Command.Early)
      schedule(after)(Command.Ring)
    case Command.Early             => fail(TooEarly)
    case Command.Ring              => emit(Event.Rang(context))
  }
}

object Rings extends View[String, List[String]] {
  def initial = Nil

  val on = from(Alarm) { case (id, Alarm.Event.Rang(setBy)) => at(id)(_ :+ setBy) }
}

val Alarms = Model[String](Alarm)(Rings)
