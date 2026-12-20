package shop

import crucible.*

final case class Sku(value: String)

/**
  * The stock of one item.
  */
object Inventory extends EventSourced[Sku, Unit] {
  final case class State(stock: Int, reservations: Map[OrderId, Int]) {
    def total: Int                                    = stock + reservations.values.sum
    def reservationOf(order: OrderId): Int            = reservations.getOrElse(order, 0)
    def restock(quantity: Int): State                 = copy(stock = stock + quantity)
    def reserve(order: OrderId, quantity: Int): State =
      State(stock - quantity, reservations.updated(order, reservationOf(order) + quantity))
    def release(order: OrderId): State                = State(stock + reservationOf(order), reservations.removed(order))
    def sell(order: OrderId): State                   = copy(reservations = reservations.removed(order))
  }

  final case class OutOfStock(sku: Sku, stock: Int)
  final case class InvalidQuantity(sku: Sku, quantity: Int)

  enum Event {
    case Restocked(quantity: Int)
    case Reserved(order: OrderId, quantity: Int)
    case Released(order: OrderId, quantity: Int)
    case Sold(order: OrderId, quantity: Int)
  }

  enum Command[+E, +A] {
    case Restock(quantity: Int)                 extends Command[InvalidQuantity, Int]
    case Reserve(order: OrderId, quantity: Int) extends Command[InvalidQuantity | OutOfStock, Int]
    // An order without a reservation has nothing to release or to buy, so these two change nothing then.
    case Release(order: OrderId)                extends Command[Nothing, Unit]
    case Sell(order: OrderId)                   extends Command[Nothing, Unit]
  }

  def initial: State = State(0, Map.empty)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Restock(quantity)        =>
      mustFit(quantity)
      emit(Event.Restocked(quantity))
      state.stock
    case Command.Reserve(order, quantity) =>
      mustBePositive(quantity)
      ensure(state.stock >= quantity, OutOfStock(id, state.stock))
      emit(Event.Reserved(order, quantity))
      state.stock
    case Command.Release(order)           =>
      state.reservations.get(order).foreach(quantity => emit(Event.Released(order, quantity)))
    case Command.Sell(order)              =>
      state.reservations.get(order).foreach(quantity => emit(Event.Sold(order, quantity)))
  }

  def evolve(state: State, event: Event): State = event match {
    case Event.Restocked(quantity)       => state.restock(quantity)
    case Event.Reserved(order, quantity) => state.reserve(order, quantity)
    case Event.Released(order, _)        => state.release(order)
    case Event.Sold(order, _)            => state.sell(order)
  }

  override val invariants = List(
    onState("the stock is never negative")(_.stock >= 0),
    onState("every reservation is positive")(_.reservations.values.forall(_ > 0)),
    onState("the shop holds at most 100,000 of an item, with the reservations")(_.total <= MaxTotal),
    onCommand("an item that is reserved or released is neither created nor lost") {
      case Command.Reserve(_, _) | Command.Release(_) =>
        after.total == before.total
    },
    onCommand("an item that is sold doesn't come back to the stock") { case Command.Sell(_) => after.stock == before.stock }
  )

  def stock(sku: Id): Query[Nothing, Int] = query(sku) {
    state.stock
  }

  // The reservations count in the total, so that a release always fits.
  val MaxRestock = 10_000
  val MaxTotal   = 100_000

  private def mustFit(quantity: Int): Rule[InvalidQuantity] =
    ensure(quantity > 0 && quantity <= MaxRestock && quantity <= MaxTotal - state.total, InvalidQuantity(id, quantity))

  // Without it, reserving a negative quantity would add stock.
  private def mustBePositive(quantity: Int): Rule[InvalidQuantity] = ensure(quantity > 0, InvalidQuantity(id, quantity))
}
