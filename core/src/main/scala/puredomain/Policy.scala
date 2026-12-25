package puredomain

import scala.annotation.implicitNotFound
import scala.language.experimental.safe
import scala.reflect.ClassTag

/**
  * What a business does when something happens. It reacts to events by calling capabilities and sending commands:
  * {{{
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
  * `Payments` is a [[Capability]], which the header must name. A policy that needs several names them in a tuple, such
  * as `Policy[(Payments, Mailer)]`, and one that needs none is a `Policy[Unit]`. When one capability extends another,
  * name the more general one last, so that methods that the cases share get the right one.
  *
  * `orElse` combines the events of several aggregates. When several cases match an event, only the first one handles
  * it. Don't call a capability or send a command in the guard of a case, since this happens even when the case doesn't
  * apply.
  *
  * A runtime can handle an event again from the start, after a failure or a restart. Its calls and sends then have the
  * same [[CallKey]] as before, so that a command isn't applied twice. Two commands to one instance need two keys:
  * {{{
  * send(Account(id, Credit(amount)))
  * send(Account(id, Credit(bonus)))(using key("bonus"))
  * }}}
  */
trait Policy[Caps](using private[puredomain] val needs: Policy.Needs[Policy.Listed[Caps]]) extends Subscriber {
  final type Source = Subscriber.Source[(Policy.Implementations[Policy.Listed[Caps]], Policy.Job) -> Boolean]

  /**
    * The result type of a method that the cases share. The method can call capabilities and send commands as the cases
    * do:
    * {{{
    * private def charge(order: OrderId, customer: Customer): Handling[Payment] = Payments.charge(order, customer)
    * }}}
    * A method that ends with a `send` whose outcome is ignored can leave out the type of its rejections:
    * {{{
    * private def cancel(order: OrderId, reason: String, customer: Customer): Handling[Either[?, Unit]] =
    *   send(Order(order, Order.Command.Cancel(reason)), customer)
    * }}}
    */
  final protected type Handling[A] = Policy.Job ?-> Policy.Using[Policy.Listed[Caps], A]

  /**
    * How often and how soon a runtime tries an event again after a failure.
    */
  val retries: Retries = Retries.default

  /**
    * Handles the events that the policy gave up on, when its last attempt failed or was interrupted. What `on` did isn't
    * undone. `onFailure` can run more than once, and an event that it doesn't handle becomes a dead letter.
    */
  def onFailure: Subscriber.Sources[Source] = new Subscriber.Sources(Nil)

  /**
    * Handles the events of `aggregate` that `react` matches, each with the id of its instance. A case can end with a
    * `send`, whose outcome is then ignored.
    */
  final protected def from(aggregate: Decider)(
    react: Handling[PartialFunction[(aggregate.Id, aggregate.Event), Unit | Either[Any, Any]]]
  ): Subscriber.Sources[Source] = new Subscriber.Sources[Source](
    List(
      new Subscriber.Source(aggregate)(event =>
        (implementations, job) => {
          val cases = implementations.give(react(using job))
          if (job.isOpen) cases.lift(event).isDefined else cases.isDefinedAt(event)
        }
      )
    )
  )

  /**
    * The key that the calls and sends share while the policy handles an event. `key("refund")` is another one, for a
    * second call to the same provider or a second command to the same instance.
    */
  final protected def key(using @implicitNotFound("key can only be used inside a policy.") job: Policy.Job): CallKey = job.key

  /**
    * Sends `request` with `context`, and returns its reply or its rejection.
    */
  final protected def send[E, A, C](request: Request[?, E, A], context: C)(
    using key: CallKey
  )(
    using @implicitNotFound("send can only be called inside a policy.") job: Policy.Job,
    reads: Model.Reads[request.aggregate.Context, C]
  ): Either[E, A] = job.send(request, reads.context(context), key)

  /**
    * Sends `request` to an aggregate that reads no context.
    */
  final protected def send[E, A](request: Request[?, E, A])(
    using key: CallKey
  )(
    using @implicitNotFound("send can only be called inside a policy.") job: Policy.Job,
    reads: Model.Reads[request.aggregate.Context, Unit]
  ): Either[E, A] = send(request, ())
}

object Policy {

  /**
    * The handling of one event by a policy.
    */
  @implicitNotFound("This can only be called inside a policy, which gives it a CallKey.")
  trait Job {
    private[puredomain] def send[E, A](request: Request[?, E, A], context: request.aggregate.Context, key: CallKey): Either[E, A]
    private[puredomain] def key: CallKey

    // When false, the policy only says whether a case matches the event, without running it.
    private[puredomain] def isOpen: Boolean
  }

  final private[puredomain] class Bound[Caps](val policy: Policy[Caps], val name: String, val implementations: Implementations[Listed[Caps]])

  /**
    * The capabilities `Caps` of a policy's header, as a tuple.
    */
  type Listed[Caps] <: Tuple = Caps match {
    case Unit  => EmptyTuple
    case Tuple => Caps & Tuple
    case _     => Caps *: EmptyTuple
  }

  /**
    * An `A` that can use the capabilities `Caps`.
    */
  type Using[Caps <: Tuple, A] = Caps match {
    case EmptyTuple  => A
    case cap *: caps => cap ?-> Using[caps, A]
  }

  /**
    * The implementations of the capabilities `Caps`.
    */
  sealed trait Implementations[Caps <: Tuple] {
    private[puredomain] def give[A](body: Using[Caps, A]): A
  }

  /**
    * The capabilities that a policy needs, for which a runtime finds implementations.
    */
  sealed trait Needs[Caps <: Tuple] extends caps.Pure {

    // The first implementation of each capability, or the capabilities that have none.
    private[puredomain] def provide(implementations: Seq[Any]): Either[List[Class[?]], Implementations[Caps]]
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
