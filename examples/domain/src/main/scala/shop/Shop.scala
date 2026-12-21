package shop

import crucible.*

final case class Customer(name: String)

val Shop = Model(Inventory, Order, Delivery)(Sales, Fulfillment)
type Shop = Shop.type
