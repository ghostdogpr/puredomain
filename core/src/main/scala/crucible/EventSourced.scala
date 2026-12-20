package crucible

import scala.annotation.implicitNotFound
import scala.language.experimental.safe

import purelogic.{Abort, EventSourcing, Reader, StateReader, Writer}

/**
  * An aggregate that records events and computes its state from them. Its commands emit events instead of setting the
  * state, and `evolve` gives the state after each event:
  * {{{
  * object Inventory extends EventSourced[Sku, Unit] {
  *   final case class State(stock: Int) {
  *     def restock(quantity: Int): State = State(stock + quantity)
  *   }
  *   enum Event {
  *     case Restocked(quantity: Int)
  *   }
  *   enum Command[+E, +A] {
  *     case Restock(quantity: Int) extends Command[Nothing, Int]
  *   }
  *   def initial = State(0)
  *   def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
  *     case Command.Restock(quantity) =>
  *       emit(Event.Restocked(quantity))
  *       state.stock
  *   }
  *   def evolve(state: State, event: Event): State = event match {
  *     case Event.Restocked(quantity) => state.restock(quantity)
  *   }
  * }
  * }}}
  * After `emit`, `state` is already the new state. A rejected command emits nothing. A runtime stores all the events of
  * each instance. The rest works as in an [[Aggregate]].
  */
trait EventSourced[I, C] extends Commands[I, C] {

  // Opaque, so that a command can't change the state without `evolve` by using PureLogic's operations.
  protected opaque type Emission <: caps.ExclusiveCapability = EventSourcing[Event, State, Nothing]

  /**
    * The result type of a method that decides a command. The method replies an `A` or rejects with an `E`. It can read
    * the state, emit events and schedule commands.
    */
  type Decide[+E, +A] = (Emission, StateReader[State], Abort[E], Reader[Call[Context, Id]], Writer[Deadline[AnyCommand]]) ?-> A

  /**
    * The state after `event`, when `state` is the one before it.
    */
  def evolve(state: State, event: Event): State

  /**
    * Records `event` and updates the state with `evolve`.
    */
  final protected def emit(event: Event)(using @implicitNotFound(Decider.outsideDecision) sourcing: Emission): Unit =
    sourcing.writeEvent(event)(using evolution)

  private val evolution: EventSourcing.Transition[Event, State, Nothing] = new EventSourcing.Transition[Event, State, Nothing] {
    def run(event: Event): (purelogic.State[State], Abort[Nothing]) ?-> Unit = purelogic.State.update(evolve(_, event))
  }

  final private[crucible] def run[E, A](state: State, call: Call[Context, Id])(body: Decide[E, A]) =
    Decider.runStored[State, Event, AnyCommand, Context, Id, E, A](state, call)(EventSourcing[Event, State, Nothing, A](body))
}
