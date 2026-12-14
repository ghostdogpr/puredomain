package shop

import crucible.Model

final case class Customer(name: String)

/**
  * A small shop: the stock of each item, the customers' orders and their deliveries.
  */
val Shop = Model[Customer](Inventory, Order, Delivery)
