package shop

import crucible.*

final case class Sku(value: String)

/**
  * The stock of one item, derived from its restocks and reservations. Any customer may restock or reserve it, so it
  * reads no context. Quantities are positive.
  */
object Inventory extends EventSourced[Sku, Unit] {
  final case class State(stock: Int) {
    def restock(quantity: Int): State = State(stock + quantity)
    def reserve(quantity: Int): State = State(stock - quantity)
  }

  final case class OutOfStock(sku: Sku, stock: Int)
  final case class InvalidQuantity(sku: Sku, quantity: Int)

  enum Event {
    case Restocked(quantity: Int)
    case Reserved(quantity: Int)
  }

  enum Command[+E, +A] {
    case Restock(quantity: Int) extends Command[InvalidQuantity, Int]
    case Reserve(quantity: Int) extends Command[InvalidQuantity | OutOfStock, Int]
  }

  def initial: State = State(0)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Restock(quantity) =>
      mustBePositive(quantity)
      emit(Event.Restocked(quantity))
      state.stock
    case Command.Reserve(quantity) =>
      mustBePositive(quantity)
      ensure(state.stock >= quantity, OutOfStock(id, state.stock))
      emit(Event.Reserved(quantity))
      state.stock
  }

  def evolve(state: State, event: Event): State = event match {
    case Event.Restocked(quantity) => state.restock(quantity)
    case Event.Reserved(quantity)  => state.reserve(quantity)
  }

  override val invariants = List(
    invariant("the stock is never negative")(_.stock >= 0),
    stepInvariant("a reservation never adds stock") { case Step(before, Command.Reserve(_), after, _) => after.stock <= before.stock }
  )

  def stock(sku: Id): Query[Nothing, Int] = query(sku) {
    state.stock
  }

  // Without it, reserving a negative quantity would add stock.
  private def mustBePositive(quantity: Int): Rule[InvalidQuantity] = ensure(quantity > 0, InvalidQuantity(id, quantity))
}
