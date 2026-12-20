package crucible

import java.time.Instant

import scala.annotation.implicitNotFound
import scala.language.experimental.safe
import scala.util.{Failure, Success, Try}

import purelogic.{Abort, Reader, StateReader, Writer}

/**
  * An [[Aggregate]], an [[EventSourced]] aggregate or a [[StateMachine]], which a model lists and a runtime runs. It
  * decides the commands of each instance, identified by an `Id`, and keeps the instance's `State`. Each command comes
  * with a `Context`.
  */
trait Decider extends caps.Pure {
  type Id
  type State
  type Context

  /**
    * The events that deciding a command emits, which views fold, usually an enum. One that emits nothing declares none.
    */
  type Event

  /**
    * What deciding a command can do, such as rejecting it with an `E` and reading the state, the context and the id.
    */
  type Decide[+E, +A]

  /**
    * What answering a query can do: read the state, reject the query with an `E`, and read the context and the id.
    */
  type Read[E, A] = (StateReader[State], Abort[E], Reader[Call[Context, Id]]) ?=> A

  /**
    * A business rule: a check that reads the state, the context and the id, and rejects with an `E`. Commands, queries,
    * transitions and other rules call it. It is a method, with or without the values it checks:
    * {{{
    * private def mustBeCustomer: Rule[NotYourOrder] = ensure(state.customer.forall(_ == context), NotYourOrder(id))
    * }}}
    * A rule can call the rules whose rejections are among its own. Scala gives an enum's case the type of the enum, so
    * a rule that rejects with one case names the case's type, as in `ensure[NoParcels.type](parcels > 0, NoParcels)`.
    */
  type Rule[E] = Read[E, Unit]

  /**
    * A query of this aggregate or state machine. It is rejected with an `E` or replies an `A`.
    */
  type Query[+E, +A] = crucible.Query[this.type, E, A]

  /**
    * The state of a new instance.
    */
  def initial: State

  /**
    * Any `Command` of this aggregate or state machine, whatever it can reject and reply.
    */
  type AnyCommand

  private[crucible] type AnyStep = Step[State, AnyCommand, Event, Context, Id]

  /**
    * The invariants: rules about every state, every accepted command or every event. A rule applies to what its cases
    * match, and is broken where it returns false or throws. The test runtime checks them after each command, and
    * exploration checks them on every state and command it reaches:
    * {{{
    * override val invariants = List(
    *   onState("the stock is never negative")(_.stock >= 0),
    *   onCommand("a reservation never adds stock") { case Reserve(_) => after.stock <= before.stock },
    *   onEvent("only an item in stock sells out") { case SoldOut => before.stock > 0 }
    * )
    * }}}
    */
  def invariants: List[Invariant[State, AnyStep]] = Nil

  /**
    * An invariant named `name` about every state, the initial one included.
    */
  final protected def onState(name: String)(holds: PartialFunction[State, Boolean]): Invariant[State, AnyStep] =
    new Invariant(name, reached => holds.applyOrElse(reached.fold(identity, _.after), _ => true))

  /**
    * An invariant named `name` about every accepted command. It can read the states `before` and `after` the command, the
    * `context`, the `id` and the time that the command read with `now`.
    */
  final protected def onCommand(name: String)(
    holds: (step: Reader[AnyStep]) ?-> PartialFunction[AnyCommand, Boolean]^{step}
  ): Invariant[State, AnyStep] =
    new Invariant(name, _.forall(step => Reader(step)(holds.applyOrElse(step.command, _ => true))))

  /**
    * An invariant named `name` about every event that an accepted command emits. It can read what `onCommand` can: `before`
    * and `after` are the states before and after the whole command, whatever other events it emits.
    */
  final protected def onEvent(name: String)(
    holds: (step: Reader[AnyStep]) ?-> PartialFunction[Event, Boolean]^{step}
  ): Invariant[State, AnyStep] =
    new Invariant(name, _.forall(step => Reader(step)(step.events.forall(holds.applyOrElse(_, _ => true)))))

  /**
    * The state before the command, in `onCommand` and `onEvent`.
    */
  final protected def before(using @implicitNotFound(Decider.outsideStep) step: Reader[AnyStep]): State = step.read.before

  /**
    * The state after the command, in `onCommand` and `onEvent`.
    */
  final protected def after(using @implicitNotFound(Decider.outsideStep) step: Reader[AnyStep]): State = step.read.after

  /**
    * The names of the invariants that the initial state or a step breaks, quoted, each with what it threw, and the first
    * exception as the cause, if there are any.
    */
  final private[crucible] def brokenInvariants(reached: Either[State, AnyStep]): Option[(rules: String, cause: Option[Throwable])] = {
    val broken = invariants.flatMap { invariant =>
      Decider.attempt(invariant.holds(reached)) match {
        case Success(true)  => None
        case Success(false) => Some((s"\"${invariant.name}\"", None))
        case Failure(error) => Some((s"\"${invariant.name}\" ($error)", Some(error)))
      }
    }
    Option.when(broken.nonEmpty)((broken.map(_._1).mkString(" and "), broken.flatMap(_._2).headOption))
  }

  /**
    * The request that sends `command`, whose own rejections and reply are unknown, to the instance whose id is `id`.
    */
  private[crucible] def request(id: Id, command: AnyCommand): Request[this.type, Any, Any]

  /**
    * Decides `body` for `call` on the instance that it targets, whose state is `state`: its outcome, the state it leaves,
    * the events it emits and the deadlines it schedules. One that is rejected leaves the same state and nothing else.
    * Runtimes, inspections and explorations all decide commands with it, and only a runtime keeps the state.
    */
  private[crucible] def run[E, A](state: State, call: Call[Context, Id])(
    body: Decide[E, A]
  ): (outcome: Either[E, A], after: State, events: Vector[Event], deadlines: Vector[Deadline[AnyCommand]])

  /**
    * The machine of a state machine, which an aggregate doesn't have.
    */
  private[crucible] def machineOf: Option[Machine[State, AnyCommand, ?, ?, ?, ?]] = None

  /**
    * The query that `body` answers on the instance whose id is `id`. Each query is a method that calls `query`, so
    * callers can only ask the queries that the aggregate declares:
    * {{{
    * def canWithdraw(account: Id, amount: Int): Query[Closed.type, Boolean] = query(account) {
    *   ensure(state.open, Closed)
    *   state.balance >= amount
    * }
    * }}}
    * The body runs when a runtime asks the query, so it can't keep a capability such as a state reader. It reads the
    * method's arguments, and the state, context and id that the runtime gives it.
    */
  final protected def query[E, A](id: Id)(body: (StateReader[State], Abort[E], Reader[Call[Context, Id]]) ?-> A): Query[E, A] =
    new crucible.Query[this.type, E, A](this)(id) { def read: aggregate.Read[E, A] = body }

  /**
    * Answers `body` for `call` on the instance that it targets, whose state is `state`.
    */
  final private[crucible] def answer[E, A](state: State, call: Call[Context, Id])(body: Read[E, A]): Either[E, A] =
    Abort[E, A](purelogic.State[State, A](state)(Reader[Call[Context, Id], A](call)(body))._2)

  /**
    * Sends `command` to this instance once `after` has passed since `now`, with the context of the command that schedules
    * it. A deadline can't be cancelled, so the scheduled command checks that it still applies:
    * {{{
    * case Command.Cancel(reason) =>
    *   ensureNot(state.isPaid, AlreadyPaid(id))
    *   update(_.cancel(reason))
    * }}}
    */
  final protected def schedule(after: Duration)(command: AnyCommand)(
    using @implicitNotFound("schedule can only be called inside a command or a transition.") deadlines: Writer[Deadline[AnyCommand]]
  ): Unit = deadlines.write(new Deadline(after, command))

  /**
    * The state of the instance, as the command, query, transition or rule reads it.
    */
  final protected def state(using @implicitNotFound(Decider.outsideRead) reader: StateReader[State]): State = reader.get

  /**
    * The context of the command or query being decided or answered.
    */
  final protected def context(using @implicitNotFound(Decider.outsideCall) call: Reader[Call[Context, Id]]): Context = call.read.context

  /**
    * The id of the instance that decides the command or answers the query.
    */
  final protected def id(using @implicitNotFound(Decider.outsideCall) call: Reader[Call[Context, Id]]): Id = call.read.id

  /**
    * The time at which the command is decided or the query answered, to the millisecond. It is the same each time that one
    * decision reads it. It comes from the clock of the node that decides, and the clocks of different nodes can differ.
    */
  final protected def now(using @implicitNotFound(Decider.outsideCall) call: Reader[Call[Context, Id]]): Instant = call.read.now

  /**
    * The operations that reject a command or a query, from PureLogic, so that user code needs no import of its own. The
    * state is read with `state`.
    */
  export purelogic.Abort.{ensure, ensureNot, fail}
  export purelogic.syntax.orFail
}

object Decider {

  // Not a Try, which lets some errors through, such as a stack that overflows.
  private[crucible] inline def attempt[A](inline work: A): Try[A] =
    try Success(work)
    catch { case error: Throwable => Failure(error) }

  /**
    * Decides `body` on a state that a runtime keeps, as `run` does for an aggregate or a state machine.
    */
  private[crucible] def runStored[S, Ev, C, Ctx, Id, E, A](state: S, call: Call[Ctx, Id])(
    body: (purelogic.State[S], Abort[E], Reader[Call[Ctx, Id]], Writer[Ev], Writer[Deadline[C]]) ?=> A
  ): (outcome: Either[E, A], after: S, events: Vector[Ev], deadlines: Vector[Deadline[C]]) =
    Abort[E, (Vector[Deadline[C]], (Vector[Ev], (S, A)))](
      Writer[Deadline[C], (Vector[Ev], (S, A))](Writer[Ev, (S, A)](purelogic.State[S, A](state)(Reader[Call[Ctx, Id], A](call)(body))))
    ) match {
      case Right((deadlines, (events, (after, reply)))) => (Right(reply), after, events, deadlines)
      case Left(rejection)                              => (Left(rejection), state, Vector.empty, Vector.empty)
    }

  // The message when `state` is read outside a call, which annotations can only take as a constant.
  final private[crucible] val outsideRead =
    "state can only be read inside a command, a query, a transition or a rule (a method returning Rule, Read or Decide)."

  // The message when `context`, `id` or `now` is read outside a call and outside `onCommand` and `onEvent`.
  final private[crucible] val outsideCall =
    "id, context and now can only be read inside a command, a query, a transition, a rule (a method returning Rule, Read or Decide), onCommand or onEvent."

  // The message when `before` or `after` is read outside `onCommand` and `onEvent`.
  final private[crucible] val outsideStep = "before and after can only be read inside onCommand or onEvent."

  // The message when `emit` is called outside a command or a transition.
  final private[crucible] val outsideDecision = "emit can only be called inside a command or a transition."
}
