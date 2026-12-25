package shop

import puredomain.*

// For each item, how many are reserved by orders that aren't paid yet, and how many were sold.
object Sales extends View[Sku, Sales.Item] {
  final case class Item(reserved: Int, sold: Int) {
    def reserve(quantity: Int): Item =
      copy(reserved = reserved + quantity)
    def release(quantity: Int): Item =
      copy(reserved = reserved - quantity)
    def sell(quantity: Int): Item    =
      Item(reserved - quantity, sold + quantity)
  }

  def initial = Item(0, 0)

  val on = from(Inventory) {
    case (sku, Inventory.Event.Reserved(_, quantity)) =>
      at(sku)(_.reserve(quantity))
    case (sku, Inventory.Event.Released(_, quantity)) =>
      at(sku)(_.release(quantity))
    case (sku, Inventory.Event.Sold(_, quantity))     =>
      at(sku)(_.sell(quantity))
  }
}
