package shop

import crucible.*

/**
  * How the shop is paid: the outcome of a charge.
  */
trait Payments {
  def charge(order: OrderId, customer: Customer)(using CallContext): Payment
}

enum Payment {
  case Charged(id: String)
  case Declined(reason: String)
  // The bank hasn't answered yet.
  case Pending
}

object Payments extends Capability[Payments]

/**
  * Charges the customer of each placed order, and pays or cancels the order.
  */
object Billing extends Policy[Payments] {
  val on = from(Order) {
    case (order, Order.Event.Placed(customer, _)) =>
      Payments.charge(order, customer) match {
        case Payment.Charged(id)      => send(Order(order, Order.Command.Pay(id)), customer)
        case Payment.Declined(reason) => send(Order(order, Order.Command.Cancel(reason)), customer)
        // The order is cancelled unless it is paid in time.
        case Payment.Pending          => ()
      }
  }
}
