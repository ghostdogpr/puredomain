package shop

import purelogic.*

import crucible.{Aggregate, Queries}

/**
  * The code that identifies an item.
  */
final case class Sku(value: String)

/**
  * The stock of one item. Any customer may restock it or reserve some of it, so it doesn't read the context and doesn't
  * declare its type.
  */
object Inventory extends Aggregate with Queries {
  type Id = Sku

  final case class State(stock: Int) {
    def restock(quantity: Int): State = State(stock + quantity)
    def reserve(quantity: Int): State = State(stock - quantity)
  }

  final case class OutOfStock(sku: Sku, stock: Int)

  enum Command[+E, +A] extends crucible.Command[E, A] {
    case Restock(quantity: Int) extends Command[Nothing, Int]
    case Reserve(quantity: Int) extends Command[OutOfStock, Int]
  }

  enum Query[+E, +A] extends crucible.Query[E, A] {
    case Stock extends Query[Nothing, Int]
  }

  def initial: State = State(0)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Restock(quantity) => updateAndGet(_.restock(quantity)).stock
    case Command.Reserve(quantity) =>
      val stock = get.stock
      ensure(stock >= quantity, OutOfStock(id, stock))
      updateAndGet(_.reserve(quantity)).stock
  }

  def read[E, A](query: Query[E, A]): Read[E, A] = query match {
    case Query.Stock => get.stock
  }
}
