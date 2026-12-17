package shop

import crucible.*

final case class Customer(name: String)

/**
  * A small shop: the stock of each item, the customers' orders and their deliveries, the sales of each item, and the
  * billing of the orders.
  */
val Shop = Model[Customer](Inventory, Order, Delivery)(Sales, Billing)
