package app

import crucible.*

/**
  * An aggregate whose state has fields with defaults that aren't empty.
  */
object Basket extends Aggregate[String, Unit] {
  final case class State(items: Set[String] = Set("apple"), note: Option[String] = Some("fresh")) {
    def fill(items: Set[String]): State = State(items, note)
    def empty: State                    = State(Set.empty, None)
  }

  enum Command[+E, +A] {
    case Fill(items: Set[String]) extends Command[Nothing, Unit]
    case Empty                    extends Command[Nothing, Unit]
  }

  def initial: State = State()

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Fill(items) => update(_.fill(items))
    case Command.Empty       => update(_.empty)
  }

  def contents(id: Id): Query[Nothing, State] = query(id)(state)
}

val Baskets = Model[Unit](Basket)
