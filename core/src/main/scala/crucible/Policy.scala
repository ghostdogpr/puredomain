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
  *   def charge(order: OrderId, customer: Customer)(using CallContext): Payment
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
  * only sends commands is a `Policy[Unit]`. Its cases are given no other capability. A capability stays in
  * policies: it never goes into commands or states. Its trait has no type parameters, since a runtime finds it by its
  * class.
  *
  * `from` and `orElse` match events as they do in a [[View]]. A guard only decides whether a case applies: a command that
  * it sends is sent even when the case doesn't apply. A model lists its policies with its views, as in
  * `Model[Customer](Inventory, Order)(Sales, Billing)`.
  *
  * A handling of an event that fails or crashes runs again from the start, as `retries` says. Its calls keep their
  * [[CallContext]] keys and its sends their ids, so each applies once, and a run that sends another command in the same
  * place fails without retries.
  */
trait Policy[Caps](using private[crucible] val needs: Policy.Needs[Policy.Listed[Caps]]) extends Subscriber {
  final type Source = Policy.Source[Caps]

  /**
    * How a runtime retries the handling of an event that fails.
    */
  val retries: Retries = Retries.default

  /**
    * Reacts to the events of `aggregate` that `react` matches, with the id of the instance that emitted each.
    * A case can end with a `send`, whose outcome is then ignored.
    */
  final protected def from(aggregate: Decider)(
    react: Policy.Job ?-> Policy.Using[Policy.Listed[Caps], PartialFunction[(aggregate.Id, aggregate.Event), Unit | Either[Any, Any]]]
  ): Subscriber.Sources[Source] = new Subscriber.Sources[Source](List(new Policy.Source[Caps](aggregate)(react)))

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
    * The handling of one event by a policy, as a runtime runs it: where its commands are sent and its capabilities found.
    */
  trait Job {
    private[crucible] def send[E, A](request: Request[?, E, A], context: request.aggregate.Context): Either[E, A]
    private[crucible] def capability[C](tag: ClassTag[C]): C
    private[crucible] def call(): CallContext
  }

  /**
    * The events of one aggregate that a policy with the capabilities `Caps` handles.
    */
  final private[crucible] class Source[Caps](val aggregate: Decider)(
    cases: Job ?-> Using[Listed[Caps], PartialFunction[(aggregate.Id, aggregate.Event), Unit | Either[Any, Any]]]
  ) extends Subscriber.Source {

    /**
      * Handles `event`, with the id of its instance, and returns whether a case matches it.
      */
    def handle(event: (aggregate.Id, aggregate.Event))(needs: Needs[Listed[Caps]], job: Job): Boolean =
      needs.give(cases(using job))(job).lift(event).isDefined
  }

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
    * The capabilities that a policy needs, which a runtime finds by their types.
    */
  sealed trait Needs[Caps <: Tuple] extends caps.Pure {
    private[crucible] def tags: List[ClassTag[?]]
    private[crucible] def give[A](body: Using[Caps, A])(job: Job): A
  }

  object Needs {
    given none: Needs[EmptyTuple] = new Needs[EmptyTuple] {
      def tags                          = Nil
      def give[A](body: A)(job: Job): A = body
    }

    given more: [C, Cs <: Tuple] => (tag: ClassTag[C], rest: Needs[Cs]) => Needs[C *: Cs] = new Needs[C *: Cs] {
      def tags                                           = tag :: rest.tags
      def give[A](body: C ?-> Using[Cs, A])(job: Job): A = rest.give(body(using job.capability(tag)))(job)
    }
  }
}
