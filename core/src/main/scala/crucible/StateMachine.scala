package crucible

import scala.annotation.implicitNotFound
import scala.language.experimental.safe

import purelogic.{Abort, Reader, Writer}

import crucible.internal.Macros

/**
  * An aggregate whose state is a state machine. Its header names the type of its ids, `I`, and of the contexts it
  * reads, `C`, as an [[Aggregate]]'s does. Its states are the cases of `State`, and its commands are the cases of
  * `Command`. `machine` declares the transitions as a case for each state, whose body is a case for each command:
  * {{{
  * import crucible.*
  *
  * object Delivery extends StateMachine[OrderId, Unit] {
  *   enum State {
  *     case Waiting
  *     case Packed(parcels: Int)
  *     case Shipped(tracking: String)
  *     case Received
  *     case Cancelled(reason: String)
  *   }
  *   enum Error { case NoParcels }
  *   enum Command {
  *     case Pack(parcels: Int)
  *     case Ship(tracking: String)
  *     case Receive
  *     case Cancel(reason: String)
  *   }
  *   import Command.*, Error.*, State.*
  *
  *   val machine = states(Waiting) {
  *     case Waiting             => {
  *       case Pack(parcels) =>
  *         ensure(parcels > 0, NoParcels)
  *         Packed(parcels)
  *     }
  *     case Packed(_)           => { case Ship(tracking) => Shipped(tracking) }
  *     case Waiting | Packed(_) => { case Cancel(reason) => Cancelled(reason) }
  *     case Shipped(_)          => { case Receive => Received }
  *   }
  * }
  * }}}
  * A caller sends a command as a [[Request]], such as `Delivery(order, Pack(2))`, and asks queries as with an
  * aggregate. A command that the current state doesn't accept is rejected with `NotAllowed`. A state that no case
  * names, such as `Cancelled`, is final. Problems of the graph, such as a state that can't be reached or a case that
  * never applies, are compile errors.
  *
  * A command that a case doesn't accept, by its pattern or its guard, falls through to the next case that matches the
  * state. A transition that rejects the command ends the decision. When Bob sends `Assign("")` to a ticket, this
  * assigns him:
  * {{{
  * case Open => { case Assign(name) if name.nonEmpty => Assigned(name) }
  * case Open => { case Assign(_) => Assigned(context.name) }
  * }}}
  * Without the second case, the command is rejected with `NotAllowed`. This rejects it with `MissingName`:
  * {{{
  * case Open => {
  *   case Assign(name) =>
  *     ensure(name.nonEmpty, MissingName)
  *     Assigned(name)
  * }
  * }}}
  * A transition that several states share is declared once. It goes in a case such as `Waiting | Packed(_)`, `_: Active`
  * for a sealed group or `_` for every state that a case names, or in a val declared first and combined with `orElse`.
  * A transition can call a [[Decider.Rule]], and the graph shows its rejections.
  *
  * A transition can emit events of the `Event` type with `emit`, and send a command to its own instance later with
  * `schedule`, before it returns the next state.
  */
trait StateMachine[I, C](using reads: Decider.Reads[C]) extends Decider {
  final type Id      = I
  final type Context = C

  final private[crucible] def readsNone: Boolean = reads.none

  /**
    * The rejections of the transitions, other than `NotAllowed`. A state machine that rejects nothing declares none.
    */
  type Error

  /**
    * What deciding a command can do: run a transition, which sets the state, emits events and schedules commands, and
    * reject the command.
    */
  type Decide[+E, +A] = (purelogic.State[State], Abort[E], Reader[Call[Context, Id]], Writer[Event], Writer[Deadline[Command]]) ?-> A

  /**
    * The commands: an enum, a sealed trait or a sealed abstract class, whose cases don't extend one another.
    */
  type Command

  final type AnyCommand = Command

  def machine: Machine[State, Command, Error, Event, Context, Id]

  final def initial: State = machine.initial

  /**
    * The state machine as a Mermaid state diagram, which GitHub and many documentation tools draw.
    */
  final def mermaid: String = machine.graph.mermaid

  /**
    * The rejection of a command that the current state doesn't accept.
    */
  final case class NotAllowed(state: State, command: Command)

  /**
    * The request that sends `command` to the instance whose id is `id`, as in `Delivery(order, Pack(2))`. It is rejected
    * with `NotAllowed` or an `Error`, and replies nothing.
    */
  final def apply(id: Id, command: Command): Request[this.type, NotAllowed | Error, Unit] = {
    val sent = command
    new Request[this.type, NotAllowed | Error, Unit](this)(id) {
      def command: aggregate.AnyCommand                      = sent
      def decide: aggregate.Decide[NotAllowed | Error, Unit] =
        purelogic.State.set(machine.decide(summon, sent, summon, summon, summon, summon).getOrElse(fail(NotAllowed(state, sent))))
    }
  }

  final override private[crucible] def machineOf: Option[Machine[State, Command, ?, ?, ?, ?]] = Some(machine)

  final private[crucible] def request(id: Id, command: Command): Request[this.type, Any, Any] = apply(id, command)

  final private[crucible] def run[E, A](state: State, context: Context, id: Id)(body: Decide[E, A]) =
    Decider.runStored(state, new Call(context, id))(body)

  /**
    * Emits `event`, one of this state machine's own events, in a transition.
    */
  final protected def emit(event: Event)(using @implicitNotFound(Decider.outsideDecision) events: Writer[Event]): Unit = events.write(event)

  /**
    * The state machine that starts in `initial` and whose transitions are `cases`, as described above.
    */
  inline def states(inline initial: State)(
    inline cases: Transitions[State, Command, Error, Event, Context, Id]
  ): Machine[State, Command, Error, Event, Context, Id] = ${ Macros.states[State, Command, Error, Event, Context, Id]('initial, 'cases) }
}
