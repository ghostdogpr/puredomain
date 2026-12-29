package shop

import puredomain.*

object Orders extends View[(Customer, OrderId), Order.Status] {
  def initial = Order.Status.Open

  override val fill = fromState(Order) {
    case (order, Order.State(Some(customer), _, status)) if status != Order.Status.Open =>
      update((customer, order))(_ => status)
  }

  val on = from(Order) {
    case (order, Order.Event.Placed(customer, _, _))         =>
      update((customer, order))(_ => Order.Status.Placed)
    case (order, Order.Event.Paid(customer, _, payment))     =>
      update((customer, order))(_ => Order.Status.Paid(payment))
    case (order, Order.Event.Cancelled(customer, _, reason)) =>
      update((customer, order))(_ => Order.Status.Cancelled(reason))
  }
}
