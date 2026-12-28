package app

import puredomain.*

// The bill of a guest. Only a payment emits an event.
object Bill extends Aggregate[String, Unit] {
  final case class State(items: Int, paid: Int) {
    def order: State            = copy(items = items + 1)
    def pay(amount: Int): State = copy(paid = paid + amount)
  }

  enum Event {
    case Paid(amount: Int)
  }

  final case class TooMuch(paid: Int)

  enum Command[+E, +A] {
    case Order               extends Command[Nothing, Int]
    case Pay(amount: Int)    extends Command[Nothing, Int]
    case Refund(amount: Int) extends Command[TooMuch, Int]
  }

  def initial: State = State(0, 0)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Order          =>
      update(_.order)
      state.items
    case Command.Pay(amount)    => pay(amount)
    case Command.Refund(amount) =>
      ensure(amount <= state.paid, TooMuch(state.paid))
      pay(-amount)
  }

  private def pay(amount: Int): Decide[Nothing, Int] = {
    update(_.pay(amount))
    emit(Event.Paid(amount))
    state.paid
  }
}

// What each guest has paid, and what all of them have.
object Income extends View[String, Int] {
  def initial = 0

  override val fill = fromState(Bill) { case (guest, bill) => add(guest, bill.paid) }

  val on = from(Bill) { case (guest, Bill.Event.Paid(amount)) => add(guest, amount) }

  private def add(guest: String, amount: Int)(using View.Changes[String, Int]): Unit = {
    at(guest)(_ + amount)
    at("all")(_ + amount)
  }
}

// How each guest reached this view.
object Visits extends View[String, List[String]] {
  def initial = Nil

  override val fill = fromState(Bill) { case (guest, Bill.State(items, paid)) => at(guest)(_ :+ s"had $items items and paid $paid") }

  val on = from(Bill) { case (guest, Bill.Event.Paid(amount)) => at(guest)(_ :+ s"paid $amount") }
}

val Restaurant = Model(Bill)
