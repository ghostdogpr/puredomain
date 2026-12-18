package app

import crucible.*

/**
  * An aggregate whose state has fields with defaults that aren't empty, and one of a recursive type.
  */
object Basket extends Aggregate[String, Unit] {
  final case class State(items: Set[String] = Set("apple"), note: Option[String] = Some("fresh"), wrap: Wrap = Wrap.Paper, weight: BigDecimal = 1) {
    def fill(items: Set[String]): State  = copy(items = items)
    def empty: State                     = copy(Set.empty, None)
    def pack(wrap: Wrap): State          = copy(wrap = wrap)
    def weigh(weight: BigDecimal): State = copy(weight = weight)
  }

  enum Wrap {
    case Paper
    case Box(lid: Option[Wrap], layers: List[Wrap], pockets: Map[Wrap, Wrap])
  }

  enum Command[+E, +A] {
    case Fill(items: Set[String])  extends Command[Nothing, Unit]
    case Empty                     extends Command[Nothing, Unit]
    case Pack(wrap: Wrap)          extends Command[Nothing, Unit]
    case Weigh(weight: BigDecimal) extends Command[Nothing, Unit]
  }

  def initial: State = State()

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Fill(items)   => update(_.fill(items))
    case Command.Empty         => update(_.empty)
    case Command.Pack(wrap)    => update(_.pack(wrap))
    case Command.Weigh(weight) => update(_.weigh(weight))
  }

  def contents(id: Id): Query[Nothing, State] = query(id)(state)
}

val Baskets = Model[Unit](Basket)
