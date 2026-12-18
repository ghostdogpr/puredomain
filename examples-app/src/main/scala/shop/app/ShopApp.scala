package shop.app

import java.util.concurrent.ConcurrentHashMap

import scala.annotation.tailrec
import scala.util.Using

import shop.*

import crucible.CallKey
import crucible.runtime.*

/**
  * A bank that charges each order once for each idempotency key, as a payment provider does.
  */
final class Bank {
  private val payments = new ConcurrentHashMap[String, String]

  def charge(order: String, customer: String, idempotencyKey: String): String =
    payments.computeIfAbsent(idempotencyKey, _ => s"$customer-$order")
}

/**
  * The shop's payments, through the bank.
  */
final class BankPayments(bank: Bank) extends Payments {
  def charge(order: OrderId, customer: Customer)(using call: CallKey): Payment =
    Payment.Charged(bank.charge(order.value, customer.name, idempotencyKey = call.key))
}

/**
  * An application that runs the shop: ann orders two teas and checks out, then Billing charges her in the background and
  * pays her order, and the sales of tea count it.
  */
object ShopApp {
  type Rejection = Inventory.InvalidQuantity | Inventory.OutOfStock | Order.NotYourOrder | Order.CheckedOut | Order.EmptyOrder | Order.InvalidQuantity

  private val ann   = Customer("ann")
  private val tea   = Sku("tea")
  private val order = OrderId("42")

  /**
    * The status of ann's order and the sales of tea, once the order is paid.
    */
  def run(bank: Bank): Either[Rejection, (Order.Status, Sales.Item)] =
    Using.resource(Runtime(Shop, Store.inMemory(), BankPayments(bank))) { shop =>
      Abort {
        shop.send(Inventory(tea, Inventory.Command.Restock(10)), ann)
        shop.send(Inventory(tea, Inventory.Command.Reserve(2)), ann)
        shop.send(Order(order, Order.Command.AddItem(tea, 2)), ann)
        shop.send(Order(order, Order.Command.CheckOut), ann, id = "checkout-42")
        val sales = awaitSales(shop)
        (shop.query(Order.status(order), ann), sales)
      }
    }

  // Billing and the views run in the background, so the sales count the order a moment after it is checked out.
  @tailrec private def awaitSales(shop: Runtime[Shop.type], tries: Int = 500): Sales.Item = {
    val sales    = shop.read(Sales(tea))
    val expected = Sales.Item(reserved = 2, sold = 2)
    if (sales == expected || tries == 0) sales
    else {
      Thread.sleep(10)
      awaitSales(shop, tries - 1)
    }
  }

  def main(args: Array[String]): Unit = println(run(new Bank))
}
