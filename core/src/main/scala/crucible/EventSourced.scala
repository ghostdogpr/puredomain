package crucible

import scala.annotation.implicitNotFound
import scala.language.experimental.safe

import purelogic.{Abort, EventSourcing, Reader, StateReader, Writer}

/**
  * An aggregate whose state is derived from its events. A command decides which events to emit, and `evolve` gives the
  * state that each event leaves. It is written as an [[Aggregate]] is, without setting the state:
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
  * After `emit`, `state` reads the state that the event leaves. A rejected command emits nothing. A runtime keeps the
  * events of each instance, so a view that folds them can be rebuilt.
  */
trait EventSourced[I, C] extends Commands[I, C] {

  // Opaque, so that a command can't use PureLogic's operations on it to change the state without `evolve`.
  protected opaque type Emission <: caps.ExclusiveCapability = EventSourcing[Event, State, Nothing]

  /**
    * What deciding a command can do: emit events, schedule commands, read the state, reject the command with an `E`, and
    * read the context and the id.
    */
  type Decide[+E, +A] = (Emission, StateReader[State], Abort[E], Reader[Call[Context, Id]], Writer[Deadline[AnyCommand]]) ?-> A

  /**
    * The state that `event` leaves, from the state before it.
    */
  def evolve(state: State, event: Event): State

  /**
    * Emits `event`, so that the state becomes the one that `evolve` gives.
    */
  final protected def emit(event: Event)(using @implicitNotFound(Decider.outsideDecision) sourcing: Emission): Unit =
    sourcing.writeEvent(event)(using evolution)

  private val evolution: EventSourcing.Transition[Event, State, Nothing] = new EventSourcing.Transition[Event, State, Nothing] {
    def run(event: Event): (purelogic.State[State], Abort[Nothing]) ?-> Unit = purelogic.State.update(evolve(_, event))
  }

  final private[crucible] def run[E, A](state: State, context: Context, id: Id)(body: Decide[E, A]) =
    Decider.runStored[State, Event, AnyCommand, Context, Id, E, A](state, new Call(context, id))(EventSourcing[Event, State, Nothing, A](body))

  final override private[crucible] def keepsHistory: Boolean = true

  final override private[crucible] def replay(state: State, events: Vector[Event]): State = events.foldLeft(state)(evolve)
}
