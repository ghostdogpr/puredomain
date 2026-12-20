package fixtures

import crucible.*

trait Transfers {
  def transfer(to: String, amount: Int)(using CallKey): String
}

object Transfers extends Capability[Transfers]

trait Notices {
  def tell(to: String, text: String)(using CallKey): Unit
}

object Notices extends Capability[Notices]

/**
  * A customer's refund, which is asked, then settled by each transfer that pays it.
  */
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

/**
  * Pays each refund that is asked, settles it with the transfer, then tells the customer. It tries three times, waiting a
  * second, then two.
  */
object Refunds extends Policy[(Transfers, Notices)] {
  override val retries = Retries(attempts = 3, first = 1.second, max = 2.seconds)

  val on = from(Refund) {
    case (refund, Refund.Event.Asked(amount)) =>
      send(Refund(refund, Refund.Command.Settle(Transfers.transfer(refund, amount))))
      Notices.tell(refund, s"refunded $amount")
  }
}

val Refunding = Model[Unit](Refund)(Refunds)

/**
  * `Refunding` in a model whose commands come with the name of their sender, which `Refund` doesn't read.
  */
val Signed = Model[String](Refund)(Refunds)

/**
  * A newer version of `Refunds`, which pays twice as much and catches what fails, as a deploy can change it while it pays a refund.
  */
object Doubled {
  object Refunds extends Policy[(Transfers, Notices)] {
    val on = from(Refund) {
      case (refund, Refund.Event.Asked(amount)) =>
        val transfer = Transfers.transfer(refund, amount * 2)
        try {
          send(Refund(refund, Refund.Command.Settle(transfer)))
          Notices.tell(refund, s"refunded ${amount * 2}")
        } catch { case _: Exception => () }
    }
  }

  val Refunding = Model[Unit](Refund)(Refunds)
}

/**
  * Deliberately makes no attempt, and waits less the more it fails.
  */
object Hasty extends Policy[Unit] {
  override val retries = Retries(attempts = 0, first = 2.seconds, max = 1.second)

  val on = from(Refund) { case _ => () }
}

val Hastily = Model[Unit](Refund)(Hasty)
