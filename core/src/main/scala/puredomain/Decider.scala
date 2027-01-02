package puredomain

import java.time.Instant

import scala.annotation.{implicitNotFound, unused}
import scala.language.experimental.safe
import scala.util.{Failure, Success, Try}

import purelogic.{Abort, Reader, StateReader, Writer}

import puredomain.internal.{Call, Deadline, Handler, Machine}

/**
  * The common interface of [[Aggregate]], [[EventSourced]] and [[StateMachine]].
  */
trait Decider extends Handler {
  type State

  /**
    * Define the events that commands can emit, usually as an enum. Omit this type if there are none.
    */
  type Event

  @implicitNotFound(Decider.outsideRead)
  protected type StateRead = StateReader[State]

  /**
    * A read-only computation that returns an `A` or rejects with an `E`.
    */
  type Read[E, A] = (StateRead, Abort[E], Reader[Call[Context, Id]]) ?=> A

  /**
    * A read-only check shared by commands, queries and transitions. It succeeds with `()` or rejects with an `E`.
    */
  type Rule[E] = Read[E, Unit]

  /**
    * A query on this aggregate returns an `A` or rejects with an `E`.
    */
  type Query[+E, +A] = puredomain.Query[this.type, E, A]

  /**
    * The state of a new instance.
    */
  def initial: State

  /**
    * Covers all commands of this aggregate, regardless of their rejection and reply types.
    */
  type AnyCommand

  private[puredomain] type AnyStep = Step[State, AnyCommand, Event, Context, Id]

  /**
    * The test runtime and state exploration check these rules. Application runtimes skip them. A rule fails if a
    * matching case returns false or throws. Define rules with `onState`, `onCommand` and `onEvent`, and `onTransition` in
    * a state machine.
    */
  def invariants: List[Invariant[State, AnyStep]] = Nil

  /**
    * Checks each matching state, including the initial state. Failures report `name`.
    */
  final protected def onState(name: String)(holds: PartialFunction[State, Boolean]): Invariant[State, AnyStep] =
    new Invariant(name, isOnState = true, reached => holds.applyOrElse(reached.fold(identity, _.after), _ => true))

  /**
    * Checks each matching accepted command. The rule can read `before`, `after`, `events`, `context`, `id` and `now`.
    */
  final protected def onCommand(name: String)(
    holds: (step: Reader[AnyStep]) ?-> PartialFunction[AnyCommand, Boolean]^{step}
  ): Invariant[State, AnyStep] =
    new Invariant(name, isOnState = false, _.forall(step => Reader(step)(holds.applyOrElse(step.command, _ => true))))

  /**
    * Checks each matching event of an accepted command. As in `onCommand`, `before` and `after` refer to the whole
    * command.
    */
  final protected def onEvent(name: String)(
    holds: (step: Reader[AnyStep]) ?-> PartialFunction[Event, Boolean]^{step}
  ): Invariant[State, AnyStep] =
    onCommand(name)(_ => events.forall(holds.applyOrElse(_, _ => true)))

  /**
    * The state before the command, in `onCommand`, `onEvent` and `onTransition`.
    */
  final protected def before(using @implicitNotFound(Decider.outsideStep) step: Reader[AnyStep]): State = step.read.before

  /**
    * The state after the command, in `onCommand`, `onEvent` and `onTransition`.
    */
  final protected def after(using @implicitNotFound(Decider.outsideStep) step: Reader[AnyStep]): State = step.read.after

  /**
    * All the events that the command emitted, in order, in `onCommand`, `onEvent` and `onTransition`.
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

  // Exploration reuses the state and event writers across decisions.
  private[puredomain] type Stored[+E, +A] =
    (purelogic.State[State], Abort[E], Reader[Call[Context, Id]], Writer[Event], Writer[Deadline[AnyCommand]]) ?-> A

  private[puredomain] trait RequestDecision[+E, +A] extends caps.Pure { def decide: Stored[E, A] }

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

  private[puredomain] trait RuntimeInstance {
    def id: Id
    def state: State
    def send[E, A](request: Request[?, E, A] { val aggregate: Decider.this.type }, context: Context): Either[E, A]
  }

  /**
    * Operations on an instance opened in a [[Transaction]].
    */
  abstract class InstanceOperations private[puredomain] (instance: RuntimeInstance) {

    /**
      * Includes changes already made by this transaction.
      */
    final def state(using @unused scope: Transaction.Scope[Nothing]): State = instance.state

    /**
      * Checks a rule against this instance, as in `payer.ensure(Account.canWithdraw(amount))`. A rejection aborts the
      * transaction.
      */
    final def ensure[E, C](rule: Rule[E], context: C = ())(
      using scope: Transaction.Scope[Nothing],
      reads: Model.Reads[Context, C],
      abort: Abort[E]
    ): Unit = abort.extractEither(answer(instance.state, new Call(reads.context(context), instance.id, scope.now))(rule))
  }

  private[puredomain] def machineOf: Option[Machine[State, AnyCommand, ?, ?, ?, ?]] = None

  /**
    * Defines a read-only query on one instance, as in `query(account) { state.balance }`.
    */
  final protected def query[E, A](id: Id)(body: (StateReader[State], Abort[E], Reader[Call[Context, Id]]) ?-> A): Query[E, A] =
    new puredomain.Query[this.type, E, A](this)(id) { def read: aggregate.Read[E, A] = body }

  final private[puredomain] def answer[E, A](state: State, call: Call[Context, Id])(body: Read[E, A]): Either[E, A] =
    Abort[E, A](purelogic.State[State, A](state)(Reader[Call[Context, Id], A](call)(body))._2)

  /**
    * Schedules a command on this instance with the same context. The delay starts at `now`. Scheduled commands cannot
    * be cancelled, so the handler must check that the command still applies.
    */
  final protected def schedule(after: Duration)(command: AnyCommand)(
    using @implicitNotFound(Decider.outsideSchedule) deadlines: Writer[Deadline[AnyCommand]]
  ): Unit = deadlines.write(new Deadline(after, command))

  /**
    * Schedules a command on this instance with the same context. It is due at the given time or immediately if
    * that time has passed. Other commands may run first.
    */
  final protected def schedule(at: Instant)(command: AnyCommand)(
    using @implicitNotFound(Decider.outsideSchedule) deadlines: Writer[Deadline[AnyCommand]],
    call: Reader[Call[Context, Id]]
  ): Unit = {
    // Round up to the next millisecond so the command never runs early.
    val due = if (at <= now) now else if (at >= Decider.Latest) Decider.Latest else at.plusNanos(999_999)
    schedule(Duration(due.toEpochMilli - now.toEpochMilli))(command)
  }

  /**
    * The current state of the instance.
    */
  final protected def state(using reader: StateRead): State = reader.get

  /**
    * The context that the command or query was sent with.
    */
  final protected def context(using @implicitNotFound(Decider.outsideCall) call: Reader[Call[Context, Id]]): Context = call.read.context

  /**
    * The id of the instance.
    */
  final protected def id(using @implicitNotFound(Decider.outsideCall) call: Reader[Call[Context, Id]]): Id = call.read.id

  /**
    * The node's time in milliseconds stays fixed throughout a decision. Clocks can differ between nodes.
    */
  final protected def now(using @implicitNotFound(Decider.outsideCall) call: Reader[Call[Context, Id]]): Instant = call.read.now

  export purelogic.Abort.{ensure, ensureNot, fail}
  export purelogic.syntax.orFail
}

object Decider {
  private val Latest = Instant.ofEpochMilli(Long.MaxValue)

  // Unlike Try, it also catches fatal errors, such as a stack overflow.
  private[puredomain] inline def attempt[A](inline work: A): Try[A] =
    try Success(work)
    catch { case error: Throwable => Failure(error) }

  final private[puredomain] val outsideRead =
    "state can only be read inside a command, a query, queryAll, queryAllBy, a transition or a rule (a method returning Rule, Read or Decide)."

  final private[puredomain] val outsideCall =
    "id, context and now can only be read inside a command, a query, a transition, a rule (a method returning Rule, Read or Decide), onCommand, onEvent or a state machine's onTransition. queryAll and queryAllBy only read state."

  final private[puredomain] val outsideStep = "before, after and events can only be read inside onCommand, onEvent or a state machine's onTransition."

  final private[puredomain] val outsideUpdate = "The state can only be changed inside a command or a method returning Decide."

  final private[puredomain] val outsideDecision = "Events can only be emitted inside a command, a transition or a method returning Decide."

  final private[puredomain] val outsideSchedule =
    "schedule can only be called inside a command, a transition or a method returning Decide."
}
