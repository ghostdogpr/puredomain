package shop

import puredomain.*

trait Payments {
  def charge(
    order: OrderId,
    customer: Customer,
    amount: Money
  )(using CallKey): Payment
  def refund(payment: String)(using CallKey): Unit
}

enum Payment {
  case Charged(id: String)
  case Declined(reason: String)
}

object Payments extends Capability[Payments]

// What the shop does when something happens to an order or to its delivery.
object Fulfillment extends Policy(Payments, Inventory, Order, Delivery) {
  import Inventory.Command.{Release, Reserve, Sell}
  import Order.Command.{Cancel, Pay}

  val on = from(Order) {
    case (order, Order.Event.Placed(customer, items, total)) =>
      val missing = items.find { (sku, quantity) =>
        send(Inventory(sku, Reserve(order, quantity))).isLeft
      }
      missing match {
        case Some((sku, _)) =>
          send(
            Order(order, Cancel(s"${sku.value} is out of stock")),
            customer
          )
        case None           =>
          Payments.charge(order, customer, total) match {
            case Payment.Charged(id)      =>
              // The order can be cancelled before the bank answers.
              if (send(Order(order, Pay(id)), customer).isLeft)
                Payments.refund(id)(using key("refund"))
            case Payment.Declined(reason) =>
              send(Order(order, Cancel(reason)), customer)
          }
      }
    case (order, Order.Event.Paid(customer, items, payment)) =>
      items.keys.foreach { sku =>
        send(Inventory(sku, Sell(order)))
      }
      send(
        Delivery(order, Delivery.Command.Prepare(payment, customer)),
        Warehouse
      )
    case (order, Order.Event.Cancelled(items, _))            =>
      items.keys.foreach { sku =>
        send(Inventory(sku, Release(order)))
      }
  } orElse from(Delivery) {
    case (_, Delivery.Event.Cancelled(payment)) =>
      Payments.refund(payment)
    case (_, Delivery.Event.Lost(payment))      =>
      Payments.refund(payment)
    case (_, Delivery.Event.Returned(payment))  =>
      Payments.refund(payment)
  }
}
