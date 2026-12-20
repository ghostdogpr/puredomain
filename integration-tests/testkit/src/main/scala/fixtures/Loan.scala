package fixtures

import java.time.Instant

import crucible.*

/**
  * The loan of a book for 14 days, which can be renewed until its end. The reader is reminded once the 14 days have passed.
  */
object Loan extends Aggregate[String, Unit] {
  final case class State(dueAt: Option[Instant], remindedAt: Option[Instant]) {
    def lend(until: Instant): State = copy(dueAt = Some(until))
    def remind(at: Instant): State  = copy(remindedAt = Some(at))
  }

  final case class TooLate(dueAt: Instant)

  enum Event {
    case Lent(at: Instant)
  }

  enum Command[+E, +A] {
    case Lend   extends Command[TooLate, Instant]
    case Remind extends Command[Nothing, Unit]
  }

  def initial: State = State(None, None)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Lend   =>
      mustBeOnTime
      val dueAt = now + 14.days
      update(_.lend(dueAt))
      emit(Event.Lent(now))
      schedule(14.days)(Command.Remind)
      dueAt
    case Command.Remind => update(_.remind(now))
  }

  def isLate(book: Id): Query[Nothing, Boolean] = query(book) {
    state.dueAt.exists(now.isAfter)
  }

  override val invariants = List(
    onCommand("a book is lent for 14 days") { case Command.Lend => after.dueAt.contains(now + 14.days) },
    onEvent("an event carries the time of its command") { case Event.Lent(at) => at == now }
  )

  private def mustBeOnTime: Rule[TooLate] = state.dueAt.foreach(dueAt => ensureNot(now.isAfter(dueAt), TooLate(dueAt)))
}

/**
  * A free trial of 14 days. A payment that comes after its end only closes it.
  */
object Trial extends StateMachine[String, Unit] {
  enum State {
    case New
    case Running(until: Instant)
    case Paid(at: Instant)
    case Closed
  }

  enum Command {
    case Start
    case Pay
  }

  import Command.*
  import State.*

  val machine = states(New) {
    case New            => { case Start => Running(now + 14.days) }
    case Running(until) => {
      case Pay if now.isBefore(until) => Paid(now)
      case Pay                        => Closed
    }
  }
}

val Library = Model(Loan, Trial)
