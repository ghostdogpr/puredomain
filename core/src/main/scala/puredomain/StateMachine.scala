package puredomain

import scala.annotation.{implicitNotFound, publicInBinary, unused}
import scala.language.experimental.safe

import purelogic.{Abort, Reader, Writer}

import puredomain.internal.{Call, Deadline, Machine, Macros, Transitions}

/**
  * An aggregate whose `machine` declares which commands each state accepts and which states they can lead to. Define
  * `State` and `Command` as enums or sealed types. An unmatched command is rejected with `NotAllowed`.
  *
  * As in [[Aggregate]], `I` is the instance id type and `C` is the context type.
  */
trait StateMachine[I, C] extends StateKeeper {
  final type Id      = I
  final type Context = C

  /**
    * Declare the rejections a transition can return beyond `NotAllowed`. Omit this type if there are none.
    */
  type Error

  /**
    * Define the accepted commands as an enum or a sealed type.
    */
  type Command

  final type AnyCommand = Command

  /**
    * A transition helper can read state, emit events and schedule commands. If it returns the next state, use the
    * specific state case as `A` so the compiler can determine the possible transitions.
    */
  type Decide[+E, +A] = (Emission, StateRead, Abort[E], Reader[Call[Context, Id]], Writer[Deadline[Command]]) ?-> A

  /**
    * Declares the transitions, as in `val machine = states(Waiting) { ... }`.
    */
  def machine: Machine[State, Command, Error, Event, Context, Id]

  final def initial: State = machine.initial

  /**
    * Renders the state machine as a Mermaid diagram.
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
    * Builds a request such as `Delivery(order, Pack(2))`. It can be rejected with `NotAllowed` or a declared `Error`.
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
    * Opens this instance in a [[Transaction]] that names the state machine.
    */
  final def apply(id: Id)(using @implicitNotFound(Transaction.unnamed) scope: Transaction.Scope[this.type]): OpenInstance =
    new OpenInstance(scope.open(this)(id))

  /**
    * An instance of this state machine inside a [[Transaction]].
    */
  final class OpenInstance private[StateMachine] (instance: RuntimeInstance) extends InstanceOperations(instance) {

    /**
      * Runs the command in the transaction. A rejection aborts the whole transaction.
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
    * Matches the current state, then the command. A failed guard tries the next case. A rejection ends the decision.
    * States that no case names are final. Unreachable states and cases are compile errors.
    */
  final protected inline def states(inline initial: State)(
    inline cases: Transitions[State, Command, Error, Event, Context, Id]
  ): Machine[State, Command, Error, Event, Context, Id] = ${ Macros.states[State, Command, Error, Event, Context, Id]('initial, 'cases) }

  /**
    * Checks each matching transition: the state before, the accepted command and the state after. As in `onCommand`, the
    * rule can read `events`, `context`, `id` and `now`.
    */
  final protected def onTransition(name: String)(
    holds: (step: Reader[AnyStep]) ?-> PartialFunction[(State, Command, State), Boolean]^{step}
  ): Invariant[State, AnyStep] =
    onCommand(name)(command => holds.applyOrElse((before, command, after), _ => true))

  /**
    * Reports a compile error for rejections missing from `Error`.
    */
  protected inline given unlisted: [E] => Abort[E] = ${ Macros.unlisted[E]("the Error of this state machine") }
}

object StateMachine {

  /**
    * Determines the declared rejection type `R`, which is `Nothing` when the machine omits `Error`.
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
