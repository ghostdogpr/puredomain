package shop

import puredomain.*

// The orders that each customer has checked out.
object Orders extends View[(Customer, OrderId), Order.Status] {
  def initial = Order.Status.Open

  override val fill = fromState(Order) {
    case (order, Order.State(Some(customer), _, status)) if status != Order.Status.Open =>
      at((customer, order))(_ => status)
  }

  val on = from(Order) {
    case (order, Order.Event.Placed(customer, _, _))         =>
      at((customer, order))(_ => Order.Status.Placed)
    case (order, Order.Event.Paid(customer, _, payment))     =>
      at((customer, order))(_ => Order.Status.Paid(payment))
    case (order, Order.Event.Cancelled(customer, _, reason)) =>
      at((customer, order))(_ => Order.Status.Cancelled(reason))
  }
}
