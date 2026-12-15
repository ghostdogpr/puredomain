package shop

import crucible.*

final case class Customer(name: String)

/**
  * A small shop: the stock of each item, the customers' orders and their deliveries, and the sales of each item.
  */
val Shop = Model[Customer](Inventory, Order, Delivery)(Sales)
