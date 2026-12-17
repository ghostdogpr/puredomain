package fixtures

import crucible.*

/**
  * Reminds whoever starts it three times: after the wait they ask for, then once a day.
  */
object Reminder extends EventSourced[String, String] {
  final case class State(reminded: List[String], started: Boolean) {
    def start: State                = copy(started = true)
    def remind(name: String): State = copy(reminded = reminded :+ name)
  }

  case object AlreadyStarted

  enum Event {
    case Started
    case Reminded(name: String)
  }

  enum Command[+E, +A] {
    case Start(after: Duration) extends Command[AlreadyStarted.type, Unit]
    case Remind                 extends Command[Nothing, Unit]
  }

  def initial: State = State(Nil, started = false)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Start(after) =>
      // The command is scheduled before the state is checked, so that a rejection undoes it.
      schedule(after)(Command.Remind)
      ensureNot(state.started, AlreadyStarted)
      emit(Event.Started)
    case Command.Remind       =>
      emit(Event.Reminded(context))
      if (state.reminded.size < 3) schedule(1.day)(Command.Remind)
  }

  def evolve(state: State, event: Event): State = event match {
    case Event.Started        => state.start
    case Event.Reminded(name) => state.remind(name)
  }
}

/**
  * What each person was reminded of, in order.
  */
object Reminded extends View[String, List[String]] {
  def initial = Nil

  val on = from(Reminder) {
    case (about, Reminder.Event.Reminded(name)) => at(name)(_ :+ about)
  }
}

val Reminders = Model[String](Reminder)(Reminded)
