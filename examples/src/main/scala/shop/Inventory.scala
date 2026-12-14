package shop

import purelogic.*

import crucible.Aggregate

final case class Sku(value: String)

/**
  * The stock of one item. Any customer may restock or reserve it, so it reads no context.
  */
object Inventory extends Aggregate[Sku, Any] {
  final case class State(stock: Int) {
    def restock(quantity: Int): State = State(stock + quantity)
    def reserve(quantity: Int): State = State(stock - quantity)
  }

  final case class OutOfStock(sku: Sku, stock: Int)

  enum Command[+E, +A] {
    case Restock(quantity: Int) extends Command[Nothing, Int]
    case Reserve(quantity: Int) extends Command[OutOfStock, Int]
  }

  def initial: State = State(0)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Restock(quantity) => updateAndGet(_.restock(quantity)).stock
    case Command.Reserve(quantity) =>
      val stock = get.stock
      ensure(stock >= quantity, OutOfStock(id, stock))
      updateAndGet(_.reserve(quantity)).stock
  }

  def stock(sku: Id): Query[Nothing, Int] = query(sku) {
    get.stock
  }
}
