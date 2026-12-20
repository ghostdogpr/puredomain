package crucible

import scala.annotation.implicitNotFound
import scala.language.experimental.safe
import scala.reflect.ClassTag

/**
  * What a business does when something happens: it reacts to the events of aggregates and state machines by calling
  * capabilities and sending commands. A capability is a plain trait, which the header names and the cases call through
  * its companion object, a [[Capability]]:
  * {{{
  * trait Payments {
  *   def charge(order: OrderId, customer: Customer)(using CallKey): Payment
  * }
  * object Payments extends Capability[Payments]
  *
  * object Billing extends Policy[Payments] {
  *   val on = from(Order) {
  *     case (order, Order.Event.Placed(customer, _)) =>
  *       Payments.charge(order, customer) match {
  *         case Payment.Charged(id)      => send(Order(order, Order.Command.Pay(id)), customer)
  *         case Payment.Declined(reason) => send(Order(order, Order.Command.Cancel(reason)), customer)
  *       }
  *   }
  * }
  * }}}
  * A policy that needs several capabilities names them in a tuple, such as `Policy[(Payments, Mailer)]`, and one that
  * only sends commands is a `Policy[Unit]`. Its cases are given no other capability. When one capability extends another,
  * name the more general one last, so that a method that the cases share is given the right one. A capability stays in
  * policies: it never goes into commands or states.
  *
  * `from` and `orElse` match events as they do in a [[View]]. A guard only decides whether a case applies: a command that
  * it sends is sent even when the case doesn't apply. A model lists its policies with its views, as in
  * `Model[Customer](Inventory, Order)(Sales, Billing)`.
  *
  * A runtime can run the handling of an event again from the start, after a failure as `retries` says, or after a
  * restart. Its calls and its sends get keys in the order they run, so each run makes them in the same order. A
  * capability returns the original result for a [[CallKey]] that it was given before, and a send that a run repeats to
  * the same instance returns the original outcome without applying the command again. A run that sends another command
  * to the same instance in the same place makes the event a dead letter. A run that sends to another instance there
  * changes that instance too, as well as the one that the first run changed.
  */
trait Policy[Caps](using private[crucible] val needs: Policy.Needs[Policy.Listed[Caps]]) extends Subscriber {
  final type Source = Subscriber.Source[(Policy.Implementations[Policy.Listed[Caps]], Policy.Job) -> Boolean]

  /**
    * An `A` that this policy makes while it handles an event. It is the result type of a method that the cases share, which
    * can then call the capabilities of the header and send commands as they do, each call with its own [[CallKey]]:
    * {{{
    * private def charge(order: OrderId, customer: Customer): Handling[Payment] = Payments.charge(order, customer)
    * }}}
    */
  final protected type Handling[A] = Policy.Job ?-> Policy.Using[Policy.Listed[Caps], A]

  /**
    * How a runtime retries the handling of an event that fails.
    */
  val retries: Retries = Retries.default

  /**
    * Reacts to the events of `aggregate` that `react` matches, with the id of the instance that emitted each.
    * A case can end with a `send`, whose outcome is then ignored.
    */
  final protected def from(aggregate: Decider)(
    react: Handling[PartialFunction[(aggregate.Id, aggregate.Event), Unit | Either[Any, Any]]]
  ): Subscriber.Sources[Source] = new Subscriber.Sources[Source](
    List(new Subscriber.Source(aggregate)(event => (implementations, job) => implementations.give(react(using job)).lift(event).isDefined))
  )

  /**
    * Sends `request` with `context`, and returns its rejection or its reply.
    */
  final protected def send[E, A](request: Request[?, E, A], context: request.aggregate.Context)(
    using @implicitNotFound("send can only be called inside a policy.") job: Policy.Job
  ): Either[E, A] = job.send(request, context)

  /**
    * Sends `request` as above, to an aggregate or a state machine that reads none, with `Unit`.
    */
  final protected def send[E, A](request: Request[?, E, A])(
    using @implicitNotFound("send can only be called inside a policy.") job: Policy.Job,
    @implicitNotFound("The aggregate or state machine of this command reads a context, so send the command with one.")
    none: Unit =:= request.aggregate.Context
  ): Either[E, A] = send(request, none(()))
}

object Policy {

  /**
    * The handling of one event by a policy, as a runtime runs it: where its commands are sent and the keys of its calls
    * come from.
    */
  trait Job {
    private[crucible] def send[E, A](request: Request[?, E, A], context: request.aggregate.Context): Either[E, A]
    private[crucible] def call(): CallKey
  }

  /**
    * A policy with the name that it is stored as and the implementations of its capabilities, which a runtime finds once, when it
    * starts.
    */
  final private[crucible] class Bound[Caps](val policy: Policy[Caps], val name: String, val implementations: Implementations[Listed[Caps]])

  /**
    * The capabilities that a policy's header names, as a tuple.
    */
  type Listed[Caps] <: Tuple = Caps match {
    case Unit  => EmptyTuple
    case Tuple => Caps & Tuple
    case _     => Caps *: EmptyTuple
  }

  /**
    * An `A` that can use each of the capabilities `Caps`.
    */
  type Using[Caps <: Tuple, A] = Caps match {
    case EmptyTuple  => A
    case cap *: caps => cap ?-> Using[caps, A]
  }

  /**
    * The implementations of the capabilities `Caps`, which a policy's cases are given.
    */
  sealed trait Implementations[Caps <: Tuple] {
    private[crucible] def give[A](body: Using[Caps, A]): A
  }

  /**
    * The capabilities that a policy needs, which a runtime finds by their types.
    */
  sealed trait Needs[Caps <: Tuple] extends caps.Pure {

    /**
      * The first of `implementations` that implements each capability, or the classes of the capabilities that none
      * implements.
      */
    private[crucible] def provide(implementations: Seq[Any]): Either[List[Class[?]], Implementations[Caps]]
  }

  object Needs {
    given none: Needs[EmptyTuple] = new Needs[EmptyTuple] {
      def provide(implementations: Seq[Any]) = Right(new Implementations[EmptyTuple] { def give[A](body: A): A = body })
    }

    given more: [C, Cs <: Tuple] => (tag: ClassTag[C], rest: Needs[Cs]) => Needs[C *: Cs] = new Needs[C *: Cs] {
      def provide(implementations: Seq[Any]) =
        (implementations.collectFirst { case tag(found) => found }, rest.provide(implementations)) match {
          case (Some(found), Right(others)) =>
            Right(new Implementations[C *: Cs] { def give[A](body: C ?-> Using[Cs, A]): A = others.give(body(using found)) })
          case (found, others)              => Left(found.fold(List[Class[?]](tag.runtimeClass))(_ => Nil) ++ others.left.getOrElse(Nil))
        }
    }
  }
}
