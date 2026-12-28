package puredomain

import java.time.Instant

import scala.annotation.{implicitNotFound, unused}
import scala.language.experimental.safe
import scala.util.{Failure, Success, Try}

import purelogic.{Abort, Reader, StateReader, Writer}

import puredomain.internal.{Call, Deadline, Handler, Machine}

/**
  * The common parent of [[Aggregate]], [[EventSourced]] and [[StateMachine]], which a model lists and a runtime runs.
  * This documentation calls all three aggregates.
  */
trait Decider extends Handler {
  type State

  /**
    * The events that the commands emit, usually an enum. Leave it out if there are none.
    */
  type Event

  /**
    * The result type of a method that answers a query, which replies an `A` or rejects with an `E`. The method can't
    * change the state.
    */
  type Read[E, A] = (StateReader[State], Abort[E], Reader[Call[Context, Id]]) ?=> A

  /**
    * The result type of a check that commands, queries, transitions and other rules share. It rejects with an `E`:
    * {{{
    * private def mustBeCustomer: Rule[NotYourOrder] = ensure(state.customer.forall(_ == context), NotYourOrder(id))
    * }}}
    * A rule whose `E` is a single case of an enum must name the type of this case, as in
    * `ensure[NoParcels.type](parcels > 0, NoParcels)`, since Scala infers the type of the whole enum.
    */
  type Rule[E] = Read[E, Unit]

  /**
    * A query of this aggregate, which replies an `A` or is rejected with an `E`.
    */
  type Query[+E, +A] = puredomain.Query[this.type, E, A]

  /**
    * The state of a new instance.
    */
  def initial: State

  /**
    * Any `Command` of this aggregate, whatever it replies or is rejected with.
    */
  type AnyCommand

  private[puredomain] type AnyStep = Step[State, AnyCommand, Event, Context, Id]

  /**
    * The rules that always hold. Each one only applies to what its cases match, and is broken when it returns false or
    * throws:
    * {{{
    * override val invariants = List(
    *   onState("the stock is never negative")(_.stock >= 0),
    *   onCommand("a reservation never adds stock") { case Reserve(_) => after.stock <= before.stock },
    *   onEvent("only an item in stock sells out") { case SoldOut => before.stock > 0 }
    * )
    * }}}
    * The test runtime checks them after each accepted command, and an exploration checks them on every state that it
    * reaches. The runtime of an application doesn't check them.
    */
  def invariants: List[Invariant[State, AnyStep]] = Nil

  /**
    * A rule about every state, including the initial one. An error shows its `name`.
    */
  final protected def onState(name: String)(holds: PartialFunction[State, Boolean]): Invariant[State, AnyStep] =
    new Invariant(name, isOnState = true, reached => holds.applyOrElse(reached.fold(identity, _.after), _ => true))

  /**
    * A rule about every accepted command. It can read the states `before` and `after` the command, the `events` that it
    * emitted, and its `context`, `id` and `now`.
    */
  final protected def onCommand(name: String)(
    holds: (step: Reader[AnyStep]) ?-> PartialFunction[AnyCommand, Boolean]^{step}
  ): Invariant[State, AnyStep] =
    new Invariant(name, isOnState = false, _.forall(step => Reader(step)(holds.applyOrElse(step.command, _ => true))))

  /**
    * A rule about every event that an accepted command emits. It can read what `onCommand` can, where `before` and
    * `after` are the states before and after the whole command.
    */
  final protected def onEvent(name: String)(
    holds: (step: Reader[AnyStep]) ?-> PartialFunction[Event, Boolean]^{step}
  ): Invariant[State, AnyStep] =
    new Invariant(name, isOnState = false, _.forall(step => Reader(step)(step.events.forall(holds.applyOrElse(_, _ => true)))))

  /**
    * The state before the command, in `onCommand` and `onEvent`.
    */
  final protected def before(using @implicitNotFound(Decider.outsideStep) step: Reader[AnyStep]): State = step.read.before

  /**
    * The state after the command, in `onCommand` and `onEvent`.
    */
  final protected def after(using @implicitNotFound(Decider.outsideStep) step: Reader[AnyStep]): State = step.read.after

  /**
    * All the events that the command emitted, in order, in `onCommand` and `onEvent`.
    */
  final protected def events(using @implicitNotFound(Decider.outsideStep) step: Reader[AnyStep]): Vector[Event] = step.read.events

  final private[puredomain] def brokenInvariants(
    reached: Either[State, AnyStep],
    invariants: List[Invariant[State, AnyStep]] = invariants
  ): Option[(rules: String, cause: Option[Throwable])] = {
    val broken = invariants.flatMap { invariant =>
      Decider.attempt(invariant.holds(reached)) match {
        case Success(true)  => None
        case Success(false) => Some((s"\"${invariant.name}\"", None))
        case Failure(error) => Some((s"\"${invariant.name}\" ($error)", Some(error)))
      }
    }
    Option.when(broken.nonEmpty)((broken.map(_._1).mkString(" and "), broken.flatMap(_._2).headOption))
  }

  private[puredomain] def request(id: Id, command: AnyCommand): Request[this.type, Any, Any]

  // A decision that writes its state and its events where the caller tells it, so that an exploration can reuse them.
  private[puredomain] type Stored[+E, +A] =
    (purelogic.State[State], Abort[E], Reader[Call[Context, Id]], Writer[Event], Writer[Deadline[AnyCommand]]) ?-> A

  private[puredomain] trait RequestDecision[+E, +A] extends caps.Pure { def decide: Stored[E, A] }

  // After a rejection, `after` is `state`, and there are no events and no deadlines.
  final private[puredomain] def run[E, A](state: State, call: Call[Context, Id])(
    body: Stored[E, A]
  ): (outcome: Either[E, A], after: State, events: Vector[Event], deadlines: Vector[Deadline[AnyCommand]]) =
    Abort[E, (Vector[Deadline[AnyCommand]], (Vector[Event], (State, A)))](
      Writer[Deadline[AnyCommand], (Vector[Event], (State, A))](
        Writer[Event, (State, A)](purelogic.State[State, A](state)(Reader[Call[Context, Id], A](call)(body)))
      )
    ) match {
      case Right((deadlines, (events, (after, reply)))) => (Right(reply), after, events, deadlines)
      case Left(rejection)                              => (Left(rejection), state, Vector.empty, Vector.empty)
    }

  // What a runtime keeps for an instance while it decides commands on it.
  private[puredomain] trait RuntimeInstance {
    def id: Id
    def state: State
    def send[E, A](request: Request[?, E, A] { val aggregate: Decider.this.type }, context: Context): Either[E, A]
  }

  /**
    * What the instances of all aggregates can do inside a [[Transaction]].
    */
  abstract class InstanceOperations private[puredomain] (instance: RuntimeInstance) {

    /**
      * The state, with the changes that the transaction has already made.
      */
    final def state(using @unused scope: Transaction.Scope[Nothing]): State = instance.state

    /**
      * Rejects the transaction if `rule` rejects this instance, with the `context` that its aggregate reads:
      * {{{
      * payer.ensure(Account.canWithdraw(amount))
      * order.ensure(Order.mustBeCustomer, customer)
      * }}}
      */
    final def ensure[E, C](rule: Rule[E], context: C = ())(
      using scope: Transaction.Scope[Nothing],
      reads: Model.Reads[Context, C],
      abort: Abort[E]
    ): Unit = abort.extractEither(answer(instance.state, new Call(reads.context(context), instance.id, scope.now))(rule))
  }

  private[puredomain] def machineOf: Option[Machine[State, AnyCommand, ?, ?, ?, ?]] = None

  /**
    * A query that `body` answers for the instance `id`. Callers can only ask the queries that the aggregate declares,
    * each as a method:
    * {{{
    * def canWithdraw(account: Id, amount: Int): Query[Closed.type, Boolean] = query(account) {
    *   ensure(state.open, Closed)
    *   state.balance >= amount
    * }
    * }}}
    */
  final protected def query[E, A](id: Id)(body: (StateReader[State], Abort[E], Reader[Call[Context, Id]]) ?-> A): Query[E, A] =
    new puredomain.Query[this.type, E, A](this)(id) { def read: aggregate.Read[E, A] = body }

  final private[puredomain] def answer[E, A](state: State, call: Call[Context, Id])(body: Read[E, A]): Either[E, A] =
    Abort[E, A](purelogic.State[State, A](state)(Reader[Call[Context, Id], A](call)(body))._2)

  /**
    * Sends `command` to this instance later, with the same context. The delay `after` starts at `now`. A scheduled
    * command can't be cancelled, so it must check that it still applies:
    * {{{
    * case Command.Cancel(reason) =>
    *   ensureNot(state.isPaid, AlreadyPaid(id))
    *   update(_.cancel(reason))
    * }}}
    */
  final protected def schedule(after: Duration)(command: AnyCommand)(
    using @implicitNotFound(Decider.outsideSchedule) deadlines: Writer[Deadline[AnyCommand]]
  ): Unit = deadlines.write(new Deadline(after, command))

  /**
    * Sends `command` to this instance at the time `at`, or at once if it has passed, with the same context:
    * {{{
    * schedule(closesAt)(Command.Close)
    * }}}
    * The command never runs before `at`, but it can run after it, so another command may come in between.
    */
  final protected def schedule(at: Instant)(command: AnyCommand)(
    using @implicitNotFound(Decider.outsideSchedule) deadlines: Writer[Deadline[AnyCommand]],
    call: Reader[Call[Context, Id]]
  ): Unit = {
    // `now` is in whole milliseconds, so a time between two of them is rounded up.
    val due = if (at <= now) now else if (at >= Decider.Latest) Decider.Latest else at.plusNanos(999_999)
    schedule(Duration(due.toEpochMilli - now.toEpochMilli))(command)
  }

  /**
    * The current state of the instance.
    */
  final protected def state(using @implicitNotFound(Decider.outsideRead) reader: StateReader[State]): State = reader.get

  /**
    * The context that the command or query was sent with.
    */
  final protected def context(using @implicitNotFound(Decider.outsideCall) call: Reader[Call[Context, Id]]): Context = call.read.context

  /**
    * The id of the instance.
    */
  final protected def id(using @implicitNotFound(Decider.outsideCall) call: Reader[Call[Context, Id]]): Id = call.read.id

  /**
    * The time at which the command or query is handled, to the millisecond. It stays the same during a whole decision.
    * It comes from the clock of the node, so it can differ a little between nodes.
    */
  final protected def now(using @implicitNotFound(Decider.outsideCall) call: Reader[Call[Context, Id]]): Instant = call.read.now

  // Exported so that user code doesn't import PureLogic.
  export purelogic.Abort.{ensure, ensureNot, fail}
  export purelogic.syntax.orFail
}

object Decider {
  private val Latest = Instant.ofEpochMilli(Long.MaxValue)

  // Unlike Try, it also catches fatal errors, such as a stack overflow.
  private[puredomain] inline def attempt[A](inline work: A): Try[A] =
    try Success(work)
    catch { case error: Throwable => Failure(error) }

  // The compile errors of the operations above when they are used in the wrong place. An annotation only takes a
  // constant.
  final private[puredomain] val outsideRead =
    "state can only be read inside a command, a query, a transition or a rule (a method returning Rule, Read or Decide)."

  final private[puredomain] val outsideCall =
    "id, context and now can only be read inside a command, a query, a transition, a rule (a method returning Rule, Read or Decide), onCommand or onEvent."

  final private[puredomain] val outsideStep = "before, after and events can only be read inside onCommand or onEvent."

  final private[puredomain] val outsideDecision = "emit can only be called inside a command, a transition or a method returning Decide."

  final private[puredomain] val outsideSchedule =
    "schedule can only be called inside a command, a transition or a method returning Decide."
}
