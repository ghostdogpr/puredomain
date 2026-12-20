package fixtures

import java.time.Instant

import crucible.*

/**
  * The points of each member, derived from what they earn and spend. Earning deliberately accepts points that aren't
  * positive, so that its rule breaks.
  */
object Points extends EventSourced[String, Unit] {
  final case class State(balance: Int) {
    def earn(points: Int): State  = State(balance + points)
    def spend(points: Int): State = State(balance - points)
  }

  final case class NotEnough(balance: Int)

  enum Event {
    case Earned(points: Int)
    case Spent(points: Int)
  }

  enum Command[+E, +A] {
    case Earn(points: Int)  extends Command[Nothing, Int]
    case Spend(points: Int) extends Command[NotEnough, Int]
  }

  def initial: State = State(0)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Earn(points)  =>
      emit(Event.Earned(points))
      state.balance
    case Command.Spend(points) =>
      // The event is emitted before the balance is checked, so that a rejection undoes it.
      emit(Event.Spent(points))
      ensure(state.balance >= 0, NotEnough(state.balance + points))
      state.balance
  }

  def evolve(state: State, event: Event): State = event match {
    case Event.Earned(points) => state.earn(points)
    case Event.Spent(points)  => state.spend(points)
  }

  override val invariants = List(
    onState("the balance is never negative")(_.balance >= 0)
  )
}

/**
  * The friends that a member referred, each once. It deliberately lets members refer themselves, and any number of friends
  * at once, so that its rules break.
  */
object Referral extends Aggregate[String, Unit] {
  final case class State(friends: List[String]) {
    def refer(friend: String): State = State(friends :+ friend)
  }

  final case class AlreadyReferred(friend: String)

  enum Event {
    case Referred(friend: String)
  }

  enum Command[+E, +A] {
    case Refer(friends: List[String]) extends Command[AlreadyReferred, Unit]
  }

  def initial: State = State(Nil)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Refer(friends) =>
      friends.foreach { friend =>
        ensure(!state.friends.contains(friend), AlreadyReferred(friend))
        emit(Event.Referred(friend))
        update(_.refer(friend))
      }
  }

  override val invariants = List(
    onEvent("a member refers someone else") { case Event.Referred(friend) => friend != id },
    onEvent("a member refers at most two friends at once") { case Event.Referred(_) => after.friends.size <= before.friends.size + 2 }
  )
}

/**
  * A member's card, which can be blocked.
  */
object Card extends StateMachine[String, Unit] {
  enum State {
    case Active
    case Blocked(reason: String)
  }

  enum Event {
    case Blocked(reason: String)
  }

  enum Command {
    case Block(reason: String)
  }

  import Command.*
  import State.*

  val machine = states(Active) {
    case Active => {
      case Block(reason) =>
        emit(Event.Blocked(reason))
        Blocked(reason)
    }
  }
}

/**
  * What happened to each member, in order. A referral is listed for both members.
  */
object Activity extends View[String, List[String]] {
  def initial = Nil

  val on = from(Points) {
    case (member, Points.Event.Earned(points)) => at(member)(_ :+ s"earned $points")
    case (member, Points.Event.Spent(points))  => at(member)(_ :+ s"spent $points")
  } orElse from(Referral) {
    case (member, Referral.Event.Referred(friend)) =>
      at(member)(_ :+ s"referred $friend")
      at(friend)(_ :+ s"referred by $member")
  } orElse from(Card) {
    case (member, Card.Event.Blocked(reason)) => at(member)(_ :+ s"blocked: $reason")
  }
}

/**
  * The points that each member earned, whatever they spent.
  */
object Earnings extends View[String, Int] {
  def initial = 0

  val on = from(Points) {
    case (member, Points.Event.Earned(points)) => at(member)(_ + points)
  }
}

/**
  * The last change to the points of each member. Its second fold matches every event, but only folds those that the
  * first one doesn't.
  */
object LastChange extends View[String, String] {
  def initial = ""

  val on = from(Points) {
    case (member, Points.Event.Earned(points)) => at(member)(_ => s"earned $points")
  } orElse from(Points) {
    case (member, _) => at(member)(_ => "changed")
  }
}

/**
  * When each member earned points or referred someone, and whether they earned them on the first day.
  */
object Timeline extends View[String, List[(String, Instant)]] {
  def initial = Nil

  val on = from(Points) {
    case (member, Points.Event.Earned(_)) if time.isBefore(Instant.EPOCH + 1.day) => at(member)(_ :+ ("early points", time))
    case (member, Points.Event.Earned(_))                                         => at(member)(_ :+ ("points", time))
  } orElse from(Referral) {
    case (member, Referral.Event.Referred(_)) => at(member)(_ :+ ("referral", time))
  }
}

val Timelines = Model(Points, Referral)(Timeline)

val Loyalty = Model(Points, Referral, Card)(Activity, Earnings, LastChange)

/**
  * Gives each member two bonuses for each friend they refer.
  */
object Bonus extends Policy[Unit] {
  val on = from(Referral) {
    case (member, Referral.Event.Referred(_)) =>
      send(Points(member, Points.Command.Earn(5)))
      send(Points(member, Points.Command.Earn(5)))
  }
}

val Bonuses = Model(Points, Referral)(Earnings, Bonus)
