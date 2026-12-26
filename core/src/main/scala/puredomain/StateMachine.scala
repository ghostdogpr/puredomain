package puredomain

import scala.annotation.{implicitNotFound, publicInBinary, unused}
import scala.language.experimental.safe

import purelogic.{Abort, Reader, StateReader, Writer}

import puredomain.internal.{Call, Deadline, Machine, Macros, Transitions}

/**
  * An aggregate that is always in one of a few named states. `State` and `Command` are enums or sealed types. `machine`
  * declares, for each state, the commands that it accepts and the states that they lead to:
  * {{{
  * import puredomain.*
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
  * A caller sends a command as `Delivery(order, Pack(2))`. A command that the current state doesn't accept is rejected
  * with `NotAllowed`. A state that no case names, such as `Cancelled`, is final. A state that can't be reached and a
  * case that never applies are compile errors.
  *
  * Several states can share a case, such as `Waiting | Packed(_)`, `_: Active` for a sealed group, or `_` for every
  * state that another case names. A transition that returns `state` stays in the current state. Before it returns, a
  * transition can emit events with `emit` and send a command to its own instance later with `schedule`.
  *
  * When the pattern or the guard of a case doesn't accept a command, the next case that matches decides. When a
  * transition rejects the command, no other case is tried. Use a guard when another case should decide, and `ensure`
  * when the caller should know what is wrong.
  */
trait StateMachine[I, C] extends StateKeeper {
  final type Id      = I
  final type Context = C

  /**
    * The rejections of the transitions, besides `NotAllowed`. Leave it out if there are none.
    */
  type Error

  /**
    * The commands, as an enum or a sealed type.
    */
  type Command

  final type AnyCommand = Command

  /**
    * The result type of a method that transitions share, which returns an `A` or rejects with an `E`. It can read the
    * state, emit events and schedule commands. When it returns the next state, `A` is the type of its case:
    * {{{
    * private def cancel(reason: String): Decide[Error, Cancelled] = {
    *   emit(Event.Cancelled(reason))
    *   Cancelled(reason)
    * }
    * }}}
    */
  type Decide[+E, +A] = (StateReader[State], Abort[E], Reader[Call[Context, Id]], Writer[Event], Writer[Deadline[Command]]) ?-> A

  /**
    * The transitions, which `states` declares, as in `val machine = states(Waiting) { ... }`.
    */
  def machine: Machine[State, Command, Error, Event, Context, Id]

  final def initial: State = machine.initial

  /**
    * The state machine as a Mermaid diagram, which GitHub and many other tools draw.
    */
  final def mermaid: String = machine.graph.mermaid

  /**
    * The rejection of a command that the current state doesn't accept, as in `Delivery.NotAllowed(Waiting, Receive)`.
    */
  final type NotAllowed = puredomain.NotAllowed[State, Command]

  /**
    * Builds and matches a `NotAllowed` of this state machine.
    */
  final val NotAllowed: puredomain.NotAllowed.type = puredomain.NotAllowed

  /**
    * The request that sends `command` to the instance `id`, as in `Delivery(order, Pack(2))`. It is rejected with
    * `NotAllowed`, or with an `Error` if this state machine declares one.
    */
  final def apply(id: Id, command: Command)(
    using rejections: StateMachine.Rejections[Error, ?]
  ): Request[this.type, NotAllowed | rejections.Type, Unit] =
    new Request(this)(
      id,
      command,
      new RequestDecision[NotAllowed | rejections.Type, Unit] {
        def decide: Stored[NotAllowed | rejections.Type, Unit] = {
          def notAllowed = NotAllowed(state, command)
          val errors     = new Abort[Error] { def fail(error: Error): Nothing = purelogic.fail(rejections.of(error, notAllowed)) }
          purelogic.State.set(machine.decide(summon, command, errors, summon, summon, summon).getOrElse(fail(notAllowed)))
        }
      }
    )

  /**
    * The instance `id`, inside a [[Transaction]] whose header names this state machine.
    */
  final def apply(id: Id)(using @implicitNotFound(Transaction.unnamed) scope: Transaction.Scope[this.type]): OpenInstance =
    new OpenInstance(scope.open(this)(id))

  /**
    * An instance of this state machine inside a [[Transaction]].
    */
  final class OpenInstance private[StateMachine] (instance: RuntimeInstance) extends InstanceOperations(instance) {

    /**
      * Handles `command` with the `context` that the state machine reads. A rejection rejects the whole transaction.
      */
    def handle[C](command: Command, context: C = ())(
      using @unused scope: Transaction.Scope[Nothing],
      reads: Model.Reads[Context, C],
      rejections: StateMachine.Rejections[Error, ?]
    )(using abort: Abort[NotAllowed | rejections.Type]): Unit =
      abort.extractEither(instance.send(StateMachine.this.apply(instance.id, command), reads.context(context)))
  }

  final override private[puredomain] def machineOf: Option[Machine[State, Command, ?, ?, ?, ?]] = Some(machine)

  final private[puredomain] def request(id: Id, command: Command): Request[this.type, Any, Any] =
    apply(id, command)(using new StateMachine.Rejections[Error, Error]([N] => (error, _) => error))

  /**
    * The state machine that starts in `initial` and whose transitions are `cases`.
    */
  final protected inline def states(inline initial: State)(
    inline cases: Transitions[State, Command, Error, Event, Context, Id]
  ): Machine[State, Command, Error, Event, Context, Id] = ${ Macros.states[State, Command, Error, Event, Context, Id]('initial, 'cases) }
}

object StateMachine {

  /**
    * Evidence that a state machine whose `Error` is `E` is rejected with an `R`, which is `Nothing` if it declares no `Error`.
    */
  final class Rejections[E, R] @publicInBinary private[puredomain] (private[puredomain] val of: [N] => (E, N) => N | R) {
    type Type = R
  }

  object Rejections {
    transparent inline given rejections: [E] => Rejections[E, ?] = ${ Macros.rejections[E] }
  }
}

/**
  * The rejection of a `command` that the current `state` of a state machine doesn't accept.
  */
final case class NotAllowed[+S, +C](state: S, command: C)
