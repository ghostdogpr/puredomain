package shop

import puredomain.*

object Orders extends View[(Customer, OrderId), Order.Status] {
  def initial = Order.Status.Open

  override val fill = fromState(Order) {
    case (order, Order.State(Some(customer), _, status)) if status != Order.Status.Open =>
      set((customer, order))(status)
  }

  val on = from(Order) {
    case (order, Order.Event.Placed(customer, _, _))         =>
      set((customer, order))(Order.Status.Placed)
    case (order, Order.Event.Paid(customer, _, payment))     =>
      set((customer, order))(Order.Status.Paid(payment))
    case (order, Order.Event.Cancelled(customer, _, reason)) =>
      set((customer, order))(Order.Status.Cancelled(reason))
  }
}
