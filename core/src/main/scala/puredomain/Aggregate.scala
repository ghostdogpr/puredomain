package puredomain

import scala.annotation.{implicitNotFound, unused}
import scala.language.experimental.safe

import purelogic.{Abort, Reader, StateReader, Writer}

import puredomain.internal.{Call, Deadline, Macros, StateIndex, StateListing}

/**
  * An aggregate stores the current state of each instance. Commands can update that state, emit events and schedule
  * commands. A rejection discards all three effects.
  *
  * `I` is the instance id type and `C` is the context type. Use `Unit` for no context. See [[EventSourced]] to keep
  * an event history.
  */
trait Aggregate[I, C] extends Commands[I, C] with StateKeeper {

  @implicitNotFound(Decider.outsideUpdate)
  protected type StateUpdate = purelogic.State[State]

  /**
    * A command handler can read and update state, emit events and schedule commands. It returns an `A` or rejects
    * with an `E`.
    */
  type Decide[+E, +A] = (StateUpdate, Abort[E], Reader[Call[Context, Id]], Emission, Writer[Deadline[AnyCommand]]) ?-> A

  final private[puredomain] def stored[E, A](body: Decide[E, A]): Stored[E, A] = body

  /**
    * Replaces the state.
    */
  final protected def set(value: State)(using state: StateUpdate): Unit = state.set(value)

  /**
    * Changes the state, as in `update(_.withdraw(amount))`.
    */
  final protected def update(change: State => State)(using state: StateUpdate): Unit = state.update(change)

  /**
    * Changes the state and returns the new one, as in `updateAndGet(_.withdraw(amount)).balance`.
    */
  final protected def updateAndGet(change: State => State)(using state: StateUpdate): State = state.updateAndGet(change)
}

private[puredomain] trait StateKeeper extends Decider {

  @implicitNotFound(Decider.outsideDecision)
  protected type Emission = Writer[Event]

  /**
    * Emits an event if the command or transition succeeds.
    */
  final protected def emit(event: Event)(using events: Emission): Unit = events.write(event)

  /**
    * Emits several events in order, as `emit` does for one.
    */
  final protected def emitAll(events: IterableOnce[Event])(using emission: Emission): Unit = emission.writeAll(events)

  /**
    * Declares a list of all saved instances, pairing each id with the result of `body`.
    */
  final protected def queryAll[A](body: StateReader[State] ?-> A): StateListing[this.type, (Id, A)] =
    new StateListing[this.type, (Id, A)](this)(None, lineOf(body))

  /**
    * Declares a list by key. Each instance appears once under each of its keys. Use a public `val`.
    * Raise `version` when you change how the keys are computed.
    */
  final protected def queryAllBy[K, A](keys: StateReader[State] ?-> IterableOnce[K], version: Int = 1)(body: StateReader[State] ?-> A)(
    using @unused declared: StateIndex.Declared
  ): StateIndex[this.type, K, (Id, A)] =
    new StateIndex[this.type, K, (Id, A)](this)(version, saved => purelogic.State[State, IterableOnce[K]](saved)(keys)._2, lineOf(body))

  private def lineOf[A](body: StateReader[State] ?-> A): (Id, State) -> (Id, A) =
    (id, saved) => (id, purelogic.State[State, A](saved)(body)._2)
}

private[puredomain] trait Commands[I, C] extends Decider {
  final type Id      = I
  final type Context = C

  /**
    * Each command case declares its rejection and reply types, as in `Command[Insufficient, Int]`.
    * Use `Nothing` for commands that cannot reject.
    */
  type Command[+E, +A]

  final type AnyCommand = Command[Any, Any]

  /**
    * A command handler returns an `A` or rejects with an `E`.
    */
  type Decide[+E, +A]

  /**
    * Defines how this aggregate handles each command.
    */
  def handle[E, A](command: Command[E, A]): Decide[E, A]

  private[puredomain] def stored[E, A](body: Decide[E, A]): Stored[E, A]

  /**
    * Builds a request for one instance, as in `Account(alice, Withdraw(20))`.
    */
  final def apply[E, A](id: Id, command: Command[E, A]): Request[this.type, E, A] =
    new Request(this)(id, command, new RequestDecision { def decide: Stored[E, A] = stored(handle(command)) })

  /**
    * Opens this instance in a [[Transaction]] that names the aggregate.
    */
  final def apply(id: Id)(using @implicitNotFound(Transaction.unnamed) scope: Transaction.Scope[this.type]): OpenInstance =
    new OpenInstance(scope.open(this)(id))

  /**
    * An instance of this aggregate inside a [[Transaction]].
    */
  final class OpenInstance private[Commands] (instance: RuntimeInstance) extends InstanceOperations(instance) {

    /**
      * Runs the command and returns its reply. A rejection aborts the whole transaction.
      */
    def handle[E, A, C](command: Command[E, A], context: C = ())(
      using @unused scope: Transaction.Scope[Nothing],
      reads: Model.Reads[Context, C],
      abort: Abort[E]
    ): A = abort.extractEither(instance.send(Commands.this.apply(instance.id, command), reads.context(context)))
  }

  final private[puredomain] def request(id: Id, command: AnyCommand): Request[this.type, Any, Any] = apply(id, command)

  /**
    * Reports a compile error for rejections missing from the command or the method.
    */
  protected inline given unlisted: [E] => Abort[E] = ${ Macros.unlisted[E]("the rejections of the command") }
}
