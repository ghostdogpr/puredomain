package shop

import puredomain.*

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
      update(sku)(_.reserve(quantity))
    case (sku, Inventory.Event.Released(_, quantity)) =>
      update(sku)(_.release(quantity))
    case (sku, Inventory.Event.Sold(_, quantity))     =>
      update(sku)(_.sell(quantity))
  }
}
