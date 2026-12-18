package crucible

import scala.annotation.implicitNotFound
import scala.language.experimental.safe

import purelogic.{Abort, Reader, Writer}

/**
  * A part of a model that decides the commands of each instance and keeps its state. It is an object whose header
  * names the type of its ids, `I`, and of the contexts it reads, `C`. Its nested `State` and `Command` types fill the
  * type members of the same names:
  * {{{
  * import crucible.*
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
  * An instance reads its id with `id`. Only its current state is kept. A caller sends a command as a [[Request]], such
  * as `Account(alice, Withdraw(20))`, and asks a query that a method builds, such as `Account.balance(alice)`.
  *
  * Each command and query comes with the model's context, such as who sends it, and the aggregate reads it with
  * `context`. A model only lists the aggregate if the model's context is of type `C`, or if `C` is `Unit`, as for an
  * aggregate that reads no context.
  *
  * A command can emit events of its `Event` type with `emit`, which the views of the model fold once the command is
  * accepted. It can also send a command to its own instance later with `schedule`. A rejected command emits and schedules
  * nothing.
  */
trait Aggregate[I, C] extends Commands[I, C] with StateKeeper {

  /**
    * The operations that write the state, from PureLogic, so that user code needs no import of its own.
    */
  export purelogic.State.{set, update}
}

/**
  * What an [[Aggregate]] and a [[StateMachine]] share: they keep their state, which a command sets.
  */
private[crucible] trait StateKeeper extends Decider {

  /**
    * What deciding a command can do: read and set the state, emit events, schedule commands, reject the command with an
    * `E`, and read the context and the id.
    */
  type Decide[+E, +A] = (purelogic.State[State], Abort[E], Reader[Call[Context, Id]], Writer[Event], Writer[Deadline[AnyCommand]]) ?-> A

  final private[crucible] def run[E, A](state: State, context: Context, id: Id)(body: Decide[E, A]) =
    Decider.runStored(state, new Call(context, id))(body)

  /**
    * Emits `event`, one of its own events, in a command or a transition.
    */
  final protected def emit(event: Event)(using @implicitNotFound(Decider.outsideDecision) events: Writer[Event]): Unit = events.write(event)
}

/**
  * What an [[Aggregate]] and an [[EventSourced]] aggregate share: their commands and how a caller sends them.
  */
private[crucible] trait Commands[I, C](using reads: Decider.Reads[C]) extends Decider {
  final type Id      = I
  final type Context = C

  final private[crucible] def readsNone: Boolean = reads.none

  /**
    * The commands, as one enum. Each case declares its rejections, a union or `Nothing`, and its reply, so a
    * `Command[E, A]` is rejected with an `E` or replies an `A`:
    * {{{
    * enum Command[+E, +A] {
    *   case Withdraw(amount: Int) extends Command[Insufficient | Closed, Int]
    * }
    * }}}
    */
  type Command[+E, +A]

  final type AnyCommand = Command[Any, Any]

  def handle[E, A](command: Command[E, A]): Decide[E, A]

  /**
    * The request that sends `command` to the instance whose id is `id`, as in `Account(alice, Withdraw(20))`.
    */
  final def apply[E, A](id: Id, command: Command[E, A]): Request[this.type, E, A] = {
    val sent = command
    new Request[this.type, E, A](this)(id) {
      def command: aggregate.AnyCommand  = sent
      def decide: aggregate.Decide[E, A] = handle(sent)
    }
  }

  final private[crucible] def request(id: Id, command: AnyCommand): Request[this.type, Any, Any] = apply(id, command)
}
