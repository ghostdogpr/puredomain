package crucible

import scala.annotation.{implicitNotFound, unused}
import scala.language.experimental.safe
import scala.util.NotGiven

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
    * The type of every command, as steps and runtimes see them.
    */
  type AnyCommand

  /**
    * The invariants, rules about every state, and the step invariants, rules about every accepted command. The test
    * runtime checks them after each command, and exploration checks them on every state it reaches:
    * {{{
    * override val invariants = List(
    *   invariant("the stock is never negative")(_.stock >= 0),
    *   stepInvariant("a reservation never adds stock") { case Step(before, Reserve(_), after, _) => after.stock <= before.stock }
    * )
    * }}}
    */
  def invariants: List[Invariant[State, AnyCommand, Context]] = Nil

  /**
    * An invariant named `name`, which `holds` for every state that it matches.
    */
  final protected def invariant(name: String)(holds: PartialFunction[State, Boolean]): Invariant[State, AnyCommand, Context] =
    Invariant.OfState(name, holds)

  /**
    * A step invariant named `name`, which `holds` for every step that it matches.
    */
  final protected def stepInvariant(name: String)(
    holds: PartialFunction[Step[State, AnyCommand, Context], Boolean]
  ): Invariant[State, AnyCommand, Context] =
    Invariant.OfStep(name, holds)

  /**
    * Matches a step in a step invariant, without an import.
    */
  final protected val Step = crucible.Step

  /**
    * The names of the invariants that `state` breaks.
    */
  final private[crucible] def brokenInvariants(state: State): List[String] =
    invariants.collect { case Invariant.OfState(name, holds) if !holds.applyOrElse(state, _ => true) => name }

  /**
    * The names of the invariants that the state after `step` breaks, and of the step invariants that `step` breaks.
    */
  final private[crucible] def brokenInvariants(step: Step[State, AnyCommand, Context]): List[String] =
    invariants.collect {
      case Invariant.OfState(name, holds) if !holds.applyOrElse(step.after, _ => true) => name
      case Invariant.OfStep(name, holds) if !holds.applyOrElse(step, _ => true)        => name
    }

  /**
    * The request that sends `command`, whose own rejections and reply are unknown, to the instance whose id is `id`.
    */
  private[crucible] def request(id: Id, command: AnyCommand): Request[this.type, Any, Any]

  /**
    * Decides `body` on the instance whose id is `id` and whose state is `state`, with `context`: its rejection, or the
    * state it leaves, the events it emits, the deadlines it schedules and its reply. Runtimes, inspections and explorations
    * all decide commands with it, and only a runtime keeps the state.
    */
  private[crucible] def run[E, A](state: State, context: Context, id: Id)(
    body: Decide[E, A]
  ): Either[E, (after: State, events: Vector[Event], deadlines: Vector[Deadline[AnyCommand]], reply: A)]

  /**
    * Whether a runtime keeps the events of each instance, from which it finds the instance's state.
    */
  private[crucible] def keepsHistory: Boolean = false

  /**
    * Whether it reads no context, with `Unit`, so that a runtime decides with `()` whatever its callers send.
    */
  private[crucible] def readsNone: Boolean

  /**
    * The state that `events` leave, from the state before them. Only a kept history is replayed, so an aggregate that keeps
    * none has no events to replay.
    */
  private[crucible] def replay(state: State, @unused events: Vector[Event]): State = state

  /**
    * The machine of a state machine, which an aggregate doesn't have.
    */
  private[crucible] def machineOf: Option[Machine[State, AnyCommand, ?, ?, ?, ?]] = None

  /**
    * The query that `body` answers on the instance whose id is `id`. Each query is a method that calls `query`, so
    * callers can only ask the queries that the aggregate declares:
    * {{{
    * def canWithdraw(account: Id, amount: Int): Query[Closed, Boolean] = query(account) {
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
    * Answers `body` on the instance whose id is `id` and whose state is `state`, with `context`.
    */
  final private[crucible] def answer[E, A](state: State, context: Context, id: Id)(body: Read[E, A]): Either[E, A] =
    Abort[E, A](purelogic.State[State, A](state)(Reader[Call[Context, Id], A](new Call(context, id))(body))._2)

  /**
    * Sends `command` to this instance once `after` has passed, with the context of the command that schedules it. A
    * deadline can't be cancelled, so the scheduled command checks that it still applies:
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
  final protected def state(using @implicitNotFound(Decider.outsideCall) reader: StateReader[State]): State = reader.get

  /**
    * The context of the command or query being decided or answered.
    */
  final protected def context(using @implicitNotFound(Decider.outsideCall) call: Reader[Call[Context, Id]]): Context = call.read.context

  /**
    * The id of the instance that decides the command or answers the query.
    */
  final protected def id(using @implicitNotFound(Decider.outsideCall) call: Reader[Call[Context, Id]]): Id = call.read.id

  /**
    * The operations that reject a command or a query, from PureLogic, so that user code needs no import of its own. The
    * state is read with `state`.
    */
  export purelogic.Abort.{ensure, ensureNot, fail}
  export purelogic.syntax.orFail
}

object Decider {

  /**
    * Whether an aggregate or a state machine whose context is `C` reads none.
    */
  final class Reads[C] private[Decider] (private[crucible] val none: Boolean)

  object Reads {
    given Reads[Unit]                             = new Reads(true)
    given [C] => NotGiven[C =:= Unit] => Reads[C] = new Reads(false)
  }

  /**
    * Decides `body` on a state that a runtime keeps, as `run` does for an aggregate or a state machine.
    */
  private[crucible] def runStored[S, Ev, C, Ctx, Id, E, A](state: S, call: Call[Ctx, Id])(
    body: (purelogic.State[S], Abort[E], Reader[Call[Ctx, Id]], Writer[Ev], Writer[Deadline[C]]) ?=> A
  ): Either[E, (after: S, events: Vector[Ev], deadlines: Vector[Deadline[C]], reply: A)] =
    Abort[E, (Vector[Deadline[C]], (Vector[Ev], (S, A)))](
      Writer[Deadline[C], (Vector[Ev], (S, A))](Writer[Ev, (S, A)](purelogic.State[S, A](state)(Reader[Call[Ctx, Id], A](call)(body))))
    ) match {
      case Right((deadlines, (events, (after, reply)))) => Right((after, events, deadlines, reply))
      case Left(rejection)                              => Left(rejection)
    }

  // The message when `state`, `context` or `id` is read outside a call, which annotations can only take as a constant.
  final private[crucible] val outsideCall =
    "state, id and context can only be read inside a command, a query, a transition or a rule (a method returning Rule, Read or Decide)."

  // The message when `emit` is called outside a command or a transition.
  final private[crucible] val outsideDecision = "emit can only be called inside a command or a transition."
}
