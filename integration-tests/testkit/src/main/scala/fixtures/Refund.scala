package fixtures

import puredomain.*

trait Transfers {
  def transfer(to: String, amount: Int)(using CallKey): String
}

object Transfers extends Capability[Transfers]

trait Notices {
  def tell(to: String, text: String)(using CallKey): Unit
}

object Notices extends Capability[Notices]

object Refund extends Aggregate[String, Unit] {
  final case class State(transfers: List[String]) {
    def settle(transfer: String): State = State(transfers :+ transfer)
  }

  enum Event {
    case Asked(amount: Int)
  }

  enum Command[+E, +A] {
    case Ask(amount: Int)         extends Command[Nothing, Unit]
    case Settle(transfer: String) extends Command[Nothing, Unit]
  }

  def initial: State = State(Nil)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Ask(amount)      => emit(Event.Asked(amount))
    case Command.Settle(transfer) => update(_.settle(transfer))
  }

  def transfers(refund: Id): Query[Nothing, List[String]] = query(refund)(state.transfers)
}

// Pays each refund, settles it with the transfer, then tells the customer.
object Refunds extends Policy(Transfers, Notices, Refund) {
  override val retries = Retries(attempts = 3, first = 1.second, max = 2.seconds)

  val on = from(Refund) {
    case (refund, Refund.Event.Asked(amount)) =>
      send(Refund(refund, Refund.Command.Settle(Transfers.transfer(refund, amount))))
      Notices.tell(refund, s"refunded $amount")
  }
}

val Refunding = Model(Refund)(Refunds)

object Payouts extends Policy(Transfers, Notices, Refund) {
  override val retries = Retries.none

  val on = from(Refund) {
    case (refund, Refund.Event.Asked(amount)) => send(Refund(refund, Refund.Command.Settle(Transfers.transfer(refund, amount))))
  }

  override val onFailure = from(Refund) {
    case (refund, Refund.Event.Asked(amount)) if amount >= 10 => Notices.tell(refund, s"$amount may be late")
  }
}

val PayingOnce = Model(Refund)(Payouts)

object PatientPayouts extends Policy(Transfers, Notices, Refund) {
  override val retries   = Refunds.retries
  val on                 = Payouts.on
  override val onFailure = Payouts.onFailure
}

// Its retries are deliberately invalid, in two ways.
object Hasty extends Policy() {
  override val retries = Retries(attempts = 0, first = 2.seconds, max = 1.second)

  val on = from(Refund) { case _ => () }
}

val Hastily = Model(Refund)(Hasty)
