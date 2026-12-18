package shop

import crucible.*

final case class OrderId(value: String)

/**
  * A customer's order. The customer who adds the first item owns it, and no other customer may change or read it.
  * Checking it out places it, and an order that isn't paid within 30 minutes is cancelled.
  */
object Order extends Aggregate[OrderId, Customer] {
  enum Event {
    case Placed(customer: Customer, items: Map[Sku, Int])
    case Paid(items: Map[Sku, Int])
    case Cancelled(reason: String)
  }

  enum Status {
    case Open
    case Placed
    case Paid(payment: String)
    case Cancelled(reason: String)
  }

  final case class State(customer: Option[Customer], items: Map[Sku, Int], status: Status) {
    def isCheckedOut: Boolean               = status != Status.Open
    def quantityOf(sku: Sku): Int           = items.getOrElse(sku, 0)
    def add(sku: Sku, quantity: Int): State = copy(items = items.updated(sku, quantityOf(sku) + quantity))
    def remove(sku: Sku): State             = copy(items = items.removed(sku))
    def checkOut: State                     = copy(status = Status.Placed)
    def pay(payment: String): State         = copy(status = Status.Paid(payment))
    def cancel(reason: String): State       = copy(status = Status.Cancelled(reason))
    def isPaid: Boolean                     = status match {
      case Status.Paid(_) => true
      case _              => false
    }
    def assignTo(customer: Customer): State = copy(customer = Some(customer))
  }

  final case class NotYourOrder(order: OrderId)
  final case class CheckedOut(order: OrderId)
  final case class EmptyOrder(order: OrderId)
  final case class NotPlaced(order: OrderId)
  final case class AlreadyPaid(order: OrderId)
  final case class InvalidQuantity(sku: Sku, quantity: Int)

  final case class Receipt(order: OrderId, customer: Customer, items: Map[Sku, Int])

  enum Command[+E, +A] {
    case AddItem(sku: Sku, quantity: Int) extends Command[NotYourOrder | CheckedOut | InvalidQuantity, Int]
    case RemoveItem(sku: Sku)             extends Command[NotYourOrder | CheckedOut, Unit]
    case CheckOut                         extends Command[NotYourOrder | CheckedOut | EmptyOrder, Receipt]
    case Pay(payment: String)             extends Command[NotYourOrder | NotPlaced | AlreadyPaid, Unit]
    case Cancel(reason: String)           extends Command[NotYourOrder | NotPlaced | AlreadyPaid, Unit]
  }

  def initial: State = State(None, Map.empty, Status.Open)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.AddItem(sku, quantity) =>
      mustBeOpenToCustomer
      ensure(quantity > 0, InvalidQuantity(sku, quantity))
      update(_.assignTo(context).add(sku, quantity))
      state.quantityOf(sku)
    case Command.RemoveItem(sku)        =>
      mustBeOpenToCustomer
      update(_.remove(sku))
    case Command.CheckOut               => checkOut()
    case Command.Pay(payment)           =>
      mustBeUnpaid
      update(_.pay(payment))
      emit(Event.Paid(state.items))
    case Command.Cancel(reason)         =>
      mustBeUnpaid
      update(_.cancel(reason))
      emit(Event.Cancelled(reason))
  }

  override val invariants = List(
    invariant("every quantity is positive")(_.items.values.forall(_ > 0)),
    invariant("a checked-out order has items") { case state if state.isCheckedOut => state.items.nonEmpty },
    stepInvariant("only its customer changes an order") { case Step(State(Some(customer), _, _), _, _, caller) => caller == customer },
    stepInvariant("a checked-out order keeps its items") { case Step(before, _, after, _) if before.isCheckedOut => after.items == before.items },
    stepInvariant("a paid order never changes") { case Step(before, _, after, _) if before.isPaid => after == before }
  )

  def items(order: Id): Query[NotYourOrder, Map[Sku, Int]] = query(order) {
    mustBeCustomer
    state.items
  }

  def status(order: Id): Query[NotYourOrder, Status] = query(order) {
    mustBeCustomer
    state.status
  }

  private def checkOut(): Decide[NotYourOrder | CheckedOut | EmptyOrder, Receipt] = {
    mustBeOpenToCustomer
    ensure(state.items.nonEmpty, EmptyOrder(id))
    update(_.checkOut)
    emit(Event.Placed(context, state.items))
    schedule(30.minutes)(Command.Cancel("unpaid"))
    Receipt(id, context, state.items)
  }

  private def mustBeCustomer: Rule[NotYourOrder] =
    ensure(state.customer.forall(_ == context), NotYourOrder(id))

  private def mustBeOpenToCustomer: Rule[NotYourOrder | CheckedOut] = {
    mustBeCustomer
    ensureNot(state.isCheckedOut, CheckedOut(id))
  }

  // An order that is cancelled isn't placed any more.
  private def mustBeUnpaid: Rule[NotYourOrder | NotPlaced | AlreadyPaid] = {
    mustBeCustomer
    ensureNot(state.isPaid, AlreadyPaid(id))
    ensure(state.status == Status.Placed, NotPlaced(id))
  }
}
