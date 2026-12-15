package shop

import crucible.*

/**
  * For each item, how many are reserved and how many were sold.
  */
object Sales extends View[Sku, Sales.Item] {
  final case class Item(reserved: Int, sold: Int) {
    def reserve(quantity: Int): Item = copy(reserved = reserved + quantity)
    def sell(quantity: Int): Item    = copy(sold = sold + quantity)
  }

  def initial = Item(0, 0)

  val on = from(Inventory) {
    case (sku, Inventory.Event.Reserved(quantity)) => at(sku)(_.reserve(quantity))
  } orElse from(Order) {
    case (_, Order.Event.Placed(_, items)) =>
      items.foreach((sku, quantity) => at(sku)(_.sell(quantity)))
  }
}
