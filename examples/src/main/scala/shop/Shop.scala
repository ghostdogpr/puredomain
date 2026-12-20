package shop

import crucible.*

final case class Customer(name: String)

/**
  * A small shop.
  */
val Shop = Model[Customer](Inventory, Order, Delivery)(Sales, Fulfillment)
