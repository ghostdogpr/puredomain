package shop

import crucible.*

final case class OrderId(value: String)

/**
  * An exact amount of money, in cents.
  */
final case class Money(cents: BigInt) {
  def +(other: Money): Money  = Money(cents + other.cents)
  def *(quantity: Int): Money = Money(cents * quantity)
}

/**
  * A customer's order.
  */
object Order extends Aggregate[OrderId, Customer] {
  enum Event {
    case Placed(customer: Customer, items: Map[Sku, Int], total: Money)
    case Paid(customer: Customer, items: Map[Sku, Int], payment: String)
    case Cancelled(items: Map[Sku, Int], reason: String)
  }

  enum Status {
    case Open
    case Placed
    case Paid(payment: String)
    case Cancelled(reason: String)
  }

  final case class Line(quantity: Int, price: Money)

  final case class State(customer: Option[Customer], items: Map[Sku, Line], status: Status) {
    def isCheckedOut: Boolean                             = status != Status.Open
    def total: Money                                      = items.values.foldLeft(Money(0))((sum, line) => sum + line.price * line.quantity)
    def quantities: Map[Sku, Int]                         = items.transform((_, line) => line.quantity)
    def quantityOf(sku: Sku): Int                         = items.get(sku).fold(0)(_.quantity)
    def add(sku: Sku, quantity: Int, price: Money): State = copy(items = items.updated(sku, Line(quantityOf(sku) + quantity, price)))
    def remove(sku: Sku): State                           = copy(items = items.removed(sku))
    def checkOut: State                                   = copy(status = Status.Placed)
    def pay(payment: String): State                       = copy(status = Status.Paid(payment))
    def cancel(reason: String): State                     = copy(status = Status.Cancelled(reason))
    def isPaid: Boolean                                   = status match {
      case Status.Paid(_) => true
      case _              => false
    }
    def assignTo(customer: Customer): State               = copy(customer = Some(customer))
  }

  final case class NotYourOrder(order: OrderId)
  final case class CheckedOut(order: OrderId)
  final case class EmptyOrder(order: OrderId)
  final case class NotPlaced(order: OrderId)
  final case class AlreadyPaid(order: OrderId)
  final case class InvalidQuantity(sku: Sku, quantity: Int)

  final case class Receipt(order: OrderId, customer: Customer, items: Map[Sku, Line], total: Money)
  final case class Summary(items: Map[Sku, Line], total: Money, status: Status)

  enum Command[+E, +A] {
    case AddItem(sku: Sku, quantity: Int, price: Money) extends Command[NotYourOrder | CheckedOut | InvalidQuantity, Int]
    case RemoveItem(sku: Sku)                           extends Command[NotYourOrder | CheckedOut, Unit]
    case CheckOut                                       extends Command[NotYourOrder | CheckedOut | EmptyOrder, Receipt]
    case Pay(payment: String)                           extends Command[NotYourOrder | NotPlaced | AlreadyPaid, Unit]
    case Cancel(reason: String)                         extends Command[NotYourOrder | NotPlaced | AlreadyPaid, Unit]
  }

  def initial: State = State(None, Map.empty, Status.Open)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.AddItem(sku, quantity, price) =>
      mustBeOpenToCustomer
      mustFit(sku, quantity)
      update(_.assignTo(context).add(sku, quantity, price))
      state.quantityOf(sku)
    case Command.RemoveItem(sku)               =>
      mustBeOpenToCustomer
      update(_.remove(sku))
    case Command.CheckOut                      => checkOut()
    case Command.Pay(payment)                  =>
      mustBeUnpaid
      update(_.pay(payment))
      emit(Event.Paid(context, state.quantities, payment))
    case Command.Cancel(reason)                =>
      mustBeUnpaid
      update(_.cancel(reason))
      emit(Event.Cancelled(state.quantities, reason))
  }

  override val invariants = List(
    onState("an order holds between 1 and 100 of each item")(_.items.values.forall(line => line.quantity >= 1 && line.quantity <= MaxQuantity)),
    onState("a checked-out order has items") { case state if state.isCheckedOut => state.items.nonEmpty },
    onCommand("only its customer changes an order")(_ => before.customer.forall(_ == context)),
    onCommand("a checked-out order keeps its items and their prices") { case _ if before.isCheckedOut => after.items == before.items },
    onCommand("a paid order never changes") { case _ if before.isPaid => after == before }
  )

  def summary(order: Id): Query[NotYourOrder, Summary] = query(order) {
    mustBeCustomer
    Summary(state.items, state.total, state.status)
  }

  def status(order: Id): Query[NotYourOrder, Status] = query(order) {
    mustBeCustomer
    state.status
  }

  private def checkOut(): Decide[NotYourOrder | CheckedOut | EmptyOrder, Receipt] = {
    mustBeOpenToCustomer
    ensure(state.items.nonEmpty, EmptyOrder(id))
    update(_.checkOut)
    emit(Event.Placed(context, state.quantities, state.total))
    schedule(30.minutes)(Command.Cancel("unpaid"))
    Receipt(id, context, state.items, state.total)
  }

  private def mustBeCustomer: Rule[NotYourOrder] =
    ensure(state.customer.forall(_ == context), NotYourOrder(id))

  private def mustBeOpenToCustomer: Rule[NotYourOrder | CheckedOut] = {
    mustBeCustomer
    ensureNot(state.isCheckedOut, CheckedOut(id))
  }

  val MaxQuantity = 100

  private def mustFit(sku: Sku, quantity: Int): Rule[InvalidQuantity] =
    ensure(quantity > 0 && quantity <= MaxQuantity - state.quantityOf(sku), InvalidQuantity(sku, quantity))

  // An order that is cancelled isn't placed any more.
  private def mustBeUnpaid: Rule[NotYourOrder | NotPlaced | AlreadyPaid] = {
    mustBeCustomer
    ensureNot(state.isPaid, AlreadyPaid(id))
    ensure(state.status == Status.Placed, NotPlaced(id))
  }
}
