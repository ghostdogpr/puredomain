package shop

import puredomain.*

sealed trait User

final case class Customer(name: String) extends User

case object Warehouse extends User

val Shop = Model(Inventory, Order, Delivery)(Sales, Orders, Fulfillment)
type Shop = Shop.type
