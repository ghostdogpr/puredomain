package puredomain

import scala.annotation.{implicitNotFound, unused}
import scala.language.experimental.safe

import purelogic.{Abort, Reader, Writer}

import puredomain.internal.{Call, Deadline}

/**
  * A part of a model that decides the commands of each instance and keeps its state. It is an object that names the
  * type of its ids, `I`, and the type of the context it reads, `C`, which is `Unit` if it reads none:
  * {{{
  * import puredomain.*
  *
  * object Account extends Aggregate[AccountId, Unit] {
  *   case class State(balance: Int) {
  *     def withdraw(amount: Int): State = State(balance - amount)
  *   }
  *   case class Insufficient(account: AccountId, balance: Int)
  *   enum Command[+E, +A] {
  *     case Withdraw(amount: Int) extends Command[Insufficient, Int]
  *   }
  *   def initial = State(0)
  *   def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
  *     case Command.Withdraw(amount) =>
  *       ensure(state.balance >= amount, Insufficient(id, state.balance))
  *       update(_.withdraw(amount))
  *       state.balance
  *   }
  *   def balance(account: Id): Query[Nothing, Int] = query(account) {
  *     state.balance
  *   }
  * }
  * }}}
  * A caller sends a command as `Account(alice, Withdraw(20))` and asks a query as `Account.balance(alice)`.
  *
  * A command can also read `id`, `context` and `now`, emit events with `emit`, and send a command to its own instance
  * later with `schedule`. A rejected command changes nothing, emits nothing and schedules nothing.
  *
  * A runtime only stores the current state. It also keeps the history of an [[EventSourced]] aggregate.
  */
trait Aggregate[I, C] extends Commands[I, C] with StateKeeper {

  /**
    * The result type of a method that decides a command. The method replies an `A` or rejects with an `E`. It can read
    * and set the state, emit events and schedule commands.
    */
  type Decide[+E, +A] = (purelogic.State[State], Abort[E], Reader[Call[Context, Id]], Writer[Event], Writer[Deadline[AnyCommand]]) ?-> A

  final private[puredomain] def stored[E, A](body: Decide[E, A]): Stored[E, A] = body

  // Exported so that user code doesn't import PureLogic.
  export purelogic.State.{set, update}
}

// What an Aggregate and a StateMachine share: a runtime stores their state.
private[puredomain] trait StateKeeper extends Decider {

  /**
    * Emits `event`, in a command or a transition.
    */
  final protected def emit(event: Event)(using @implicitNotFound(Decider.outsideDecision) events: Writer[Event]): Unit = events.write(event)
}

// What an Aggregate and an EventSourced aggregate share: each command declares its own rejections and its reply.
private[puredomain] trait Commands[I, C] extends Decider {
  final type Id      = I
  final type Context = C

  /**
    * The commands, as an enum. Each case declares its rejections, which are `Nothing` if there are none, and its reply:
    * {{{
    * enum Command[+E, +A] {
    *   case Withdraw(amount: Int) extends Command[Insufficient | Closed, Int]
    * }
    * }}}
    */
  type Command[+E, +A]

  final type AnyCommand = Command[Any, Any]

  /**
    * The result type of a method that decides a command, which replies an `A` or rejects with an `E`.
    */
  type Decide[+E, +A]

  /**
    * Decides `command`, usually with a case for each command.
    */
  def handle[E, A](command: Command[E, A]): Decide[E, A]

  private[puredomain] def stored[E, A](body: Decide[E, A]): Stored[E, A]

  /**
    * The request that sends `command` to the instance `id`, as in `Account(alice, Withdraw(20))`.
    */
  final def apply[E, A](id: Id, command: Command[E, A]): Request[this.type, E, A] =
    new Request(this)(id, command, new RequestDecision { def decide: Stored[E, A] = stored(handle(command)) })

  /**
    * The instance `id`, inside a [[Transaction]] whose header names this aggregate.
    */
  final def apply(id: Id)(using @implicitNotFound(Transaction.unnamed) scope: Transaction.Scope[this.type]): OpenInstance =
    new OpenInstance(scope.open(this)(id))

  /**
    * An instance of this aggregate inside a [[Transaction]].
    */
  final class OpenInstance private[Commands] (instance: RuntimeInstance) extends InstanceOperations(instance) {

    /**
      * Handles `command` with the `context` that the aggregate reads, and returns its reply. A rejection rejects the whole
      * transaction.
      */
    def handle[E, A, C](command: Command[E, A], context: C = ())(
      using @unused scope: Transaction.Scope[Nothing],
      reads: Model.Reads[Context, C],
      abort: Abort[E]
    ): A = abort.extractEither(instance.send(Commands.this.apply(instance.id, command), reads.context(context)))
  }

  final private[puredomain] def request(id: Id, command: AnyCommand): Request[this.type, Any, Any] = apply(id, command)
}
