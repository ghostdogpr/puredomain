package shop

import purelogic.*

import crucible.{Aggregate, Call, Queries}

/**
  * The number that identifies an order.
  */
final case class OrderId(value: String)

/**
  * A customer's order: the quantity of each item, until the customer checks out. The customer who adds the first item
  * places the order, and no other customer may change it or read it.
  */
object Order extends Aggregate with Queries {
  type Id      = OrderId
  type Context = Customer

  final case class State(customer: Option[Customer], items: Map[Sku, Int], checkedOut: Boolean) {
    def quantityOf(sku: Sku): Int           = items.getOrElse(sku, 0)
    def add(sku: Sku, quantity: Int): State = copy(items = items.updated(sku, quantityOf(sku) + quantity))
    def remove(sku: Sku): State             = copy(items = items.removed(sku))
    def checkOut: State                     = copy(checkedOut = true)
    def placedBy(customer: Customer): State = copy(customer = Some(customer))
  }

  final case class NotYourOrder(order: OrderId)
  final case class CheckedOut(order: OrderId)

  /**
    * What a customer gets for checking out an order.
    */
  final case class Receipt(order: OrderId, customer: Customer, items: Map[Sku, Int])

  enum Command[+E, +A] extends crucible.Command[E, A] {
    case AddItem(sku: Sku, quantity: Int) extends Command[NotYourOrder | CheckedOut, Int]
    case RemoveItem(sku: Sku)             extends Command[NotYourOrder | CheckedOut, Unit]
    case CheckOut                         extends Command[NotYourOrder | CheckedOut, Receipt]
  }

  enum Query[+E, +A] extends crucible.Query[E, A] {
    case Items extends Query[NotYourOrder, Map[Sku, Int]]
  }

  def initial: State = State(None, Map.empty, checkedOut = false)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.AddItem(sku, quantity) =>
      mustBeOpenToCustomer()
      updateAndGet(_.placedBy(context).add(sku, quantity)).quantityOf(sku)
    case Command.RemoveItem(sku)        =>
      mustBeOpenToCustomer()
      update(_.remove(sku))
    case Command.CheckOut               =>
      mustBeOpenToCustomer()
      Receipt(id, context, updateAndGet(_.checkOut).items)
  }

  def read[E, A](query: Query[E, A]): Read[E, A] = query match {
    case Query.Items =>
      mustBeCustomer()
      get.items
  }

  // Refuses a customer other than the one who placed the order.
  private def mustBeCustomer()(using StateReader[State], Abort[NotYourOrder], Call[Customer, OrderId]): Unit =
    ensure(get.customer.forall(_ == context), NotYourOrder(id))

  // Refuses a customer other than the one who placed the order, and any change once the order is checked out.
  private def mustBeOpenToCustomer()(using StateReader[State], Abort[NotYourOrder | CheckedOut], Call[Customer, OrderId]): Unit = {
    mustBeCustomer()
    ensureNot(get.checkedOut, CheckedOut(id))
  }
}
