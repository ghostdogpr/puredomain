package shop

import crucible.*

final case class Customer(name: String)

/**
  * A small shop.
  */
val Shop = Model(Inventory, Order, Delivery)(Sales, Fulfillment)
