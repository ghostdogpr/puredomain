package shop

import crucible.Model

/**
  * Who sends a command or query to the shop.
  */
final case class Customer(name: String)

/**
  * A small shop: the stock of each item, and the customers' orders. Each command and query comes with the customer who
  * sends it.
  */
object Shop extends Model {
  type Context = Customer
  def aggregates = List(Inventory, Order)
}
