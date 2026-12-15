package shop

import crucible.*

final case class OrderId(value: String)

/**
  * A customer's order. The customer who adds the first item owns it, and no other customer may change or read it.
  * Checking it out places it.
  */
object Order extends Aggregate[OrderId, Customer] {
  enum Event {
    case Placed(customer: Customer, items: Map[Sku, Int])
  }

  final case class State(customer: Option[Customer], items: Map[Sku, Int], checkedOut: Boolean) {
    def quantityOf(sku: Sku): Int           = items.getOrElse(sku, 0)
    def add(sku: Sku, quantity: Int): State = copy(items = items.updated(sku, quantityOf(sku) + quantity))
    def remove(sku: Sku): State             = copy(items = items.removed(sku))
    def checkOut: State                     = copy(checkedOut = true)
    def ownedBy(customer: Customer): State  = copy(customer = Some(customer))
  }

  final case class NotYourOrder(order: OrderId)
  final case class CheckedOut(order: OrderId)
  final case class EmptyOrder(order: OrderId)
  final case class InvalidQuantity(sku: Sku, quantity: Int)

  final case class Receipt(order: OrderId, customer: Customer, items: Map[Sku, Int])

  enum Command[+E, +A] {
    case AddItem(sku: Sku, quantity: Int) extends Command[NotYourOrder | CheckedOut | InvalidQuantity, Int]
    case RemoveItem(sku: Sku)             extends Command[NotYourOrder | CheckedOut, Unit]
    case CheckOut                         extends Command[NotYourOrder | CheckedOut | EmptyOrder, Receipt]
  }

  def initial: State = State(None, Map.empty, checkedOut = false)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.AddItem(sku, quantity) =>
      mustBeOpenToCustomer
      ensure(quantity > 0, InvalidQuantity(sku, quantity))
      update(_.ownedBy(context).add(sku, quantity))
      state.quantityOf(sku)
    case Command.RemoveItem(sku)        =>
      mustBeOpenToCustomer
      update(_.remove(sku))
    case Command.CheckOut               => checkOut()
  }

  override val invariants = List(
    invariant("every quantity is positive")(_.items.values.forall(_ > 0)),
    invariant("a checked-out order has items") { case State(_, items, true) => items.nonEmpty },
    stepInvariant("only its customer changes an order") { case Step(State(Some(customer), _, _), _, _, caller) => caller == customer },
    stepInvariant("a checked-out order never changes") { case Step(before, _, after, _) if before.checkedOut => after == before }
  )

  def items(order: Id): Query[NotYourOrder, Map[Sku, Int]] = query(order) {
    mustBeCustomer
    state.items
  }

  private def checkOut(): Decide[NotYourOrder | CheckedOut | EmptyOrder, Receipt] = {
    mustBeOpenToCustomer
    ensure(state.items.nonEmpty, EmptyOrder(id))
    update(_.checkOut)
    emit(Event.Placed(context, state.items))
    Receipt(id, context, state.items)
  }

  private def mustBeCustomer: Rule[NotYourOrder] =
    ensure(state.customer.forall(_ == context), NotYourOrder(id))

  private def mustBeOpenToCustomer: Rule[NotYourOrder | CheckedOut] = {
    mustBeCustomer
    ensureNot(state.checkedOut, CheckedOut(id))
  }
}
