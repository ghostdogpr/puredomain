package fixtures

import crucible.*

/**
  * The stock of an item. It deliberately accepts quantities that aren't positive, so that its rules break.
  */
object Stock extends Aggregate[String, Unit] {
  final case class State(stock: Int) {
    def restock(quantity: Int): State = State(stock + quantity)
    def reserve(quantity: Int): State = State(stock - quantity)
  }

  final case class OutOfStock(stock: Int)

  enum Command[+E, +A] {
    case Restock(quantity: Int) extends Command[Nothing, Int]
    case Reserve(quantity: Int) extends Command[OutOfStock, Int]
  }

  def initial: State = State(0)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Restock(quantity) =>
      update(_.restock(quantity))
      state.stock
    case Command.Reserve(quantity) =>
      ensure(state.stock >= quantity, OutOfStock(state.stock))
      update(_.reserve(quantity))
      state.stock
  }

  override val invariants = List(
    invariant("the stock is never negative")(_.stock >= 0),
    stepInvariant("a reservation never adds stock") { case Step(before, Command.Reserve(_), after, _) => after.stock <= before.stock }
  )
}
