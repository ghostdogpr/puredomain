package puredomain

import scala.annotation.implicitNotFound
import scala.language.experimental.safe

import purelogic.{Abort, EventSourcing, Reader, Writer}

import puredomain.internal.{Call, Deadline}

/**
  * An aggregate that stores each instance's event history. Commands change state only through `emit`, which applies
  * `evolve` immediately. A rejection discards all events from the command.
  *
  * As in [[Aggregate]], `I` is the instance id type and `C` is the context type.
  */
trait EventSourced[I, C] extends Commands[I, C] {

  // Opaque, so that a command can't change the state without `evolve` by using PureLogic's operations.
  @implicitNotFound(Decider.outsideDecision)
  protected opaque type Emission <: caps.ExclusiveCapability = EventSourcing[Event, State, Nothing]

  /**
    * A command handler can read state, emit events and schedule commands. It returns an `A` or rejects with an `E`.
    */
  type Decide[+E, +A] = (Emission, StateRead, Abort[E], Reader[Call[Context, Id]], Writer[Deadline[AnyCommand]]) ?-> A

  /**
    * Computes the next state from the previous state and one event.
    */
  def evolve(state: State, event: Event): State

  /**
    * The event count that triggers a snapshot of an instance. The runtime reuses readable snapshots even after
    * `initial` or `evolve` changes.
    */
  def snapshotEvery: Int = 100

  /**
    * Records `event` and updates the state with `evolve`.
    */
  final protected def emit(event: Event)(using sourcing: Emission): Unit =
    // Named, since `unlisted` would be found first.
    sourcing.writeEvent(event)(using evolution, Abort.given_Abort_E)

  /**
    * Records several events in order, as `emit` does for one.
    */
  final protected def emitAll(events: IterableOnce[Event])(using Emission): Unit = events.iterator.foreach(emit(_))

  private val evolution: EventSourcing.Transition[Event, State, Nothing] = new EventSourcing.Transition[Event, State, Nothing] {
    def run(event: Event): (purelogic.State[State], Abort[Nothing]) ?-> Unit = purelogic.State.update(evolve(_, event))
  }

  final private[puredomain] def stored[E, A](body: Decide[E, A]): Stored[E, A] = EventSourcing[Event, State, Nothing, A](body)
}
