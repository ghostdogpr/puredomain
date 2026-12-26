package puredomain

import scala.annotation.{implicitNotFound, publicInBinary, unused}
import scala.language.experimental.safe

import puredomain.internal.{Handler, Macros}

/**
  * What a business does when something happens. It reacts to events by calling capabilities and sending commands:
  * {{{
  * object Billing extends Policy(Payments, Order) {
  *   val on = from(Order) {
  *     case (order, Order.Event.Placed(customer, _)) =>
  *       Payments.charge(order, customer) match {
  *         case Payment.Charged(id)      => send(Order(order, Order.Command.Pay(id)), customer)
  *         case Payment.Declined(reason) => send(Order(order, Order.Command.Cancel(reason)), customer)
  *       }
  *   }
  * }
  * }}}
  * The header names each [[Capability]] that the policy calls and each aggregate or [[Transaction]] that it
  * sends commands to.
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
trait Policy[N >: Capability[Nothing] & Singleton <: (Capability[?] | Handler) & Singleton](private[puredomain] val header: N*) extends Subscriber {

  // Without its lower bound, `N` would be its upper bound for an empty header, which would then allow everything.

  final type Source = Subscriber.Source[Policy.Job[N] -> Boolean]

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
  final protected type Handling[A] = Policy.Job[N] ?-> A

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
        job => {
          val cases = react(using job)
          if (job.isOpen) cases.lift(event).isDefined else cases.isDefinedAt(event)
        }
      )
    )
  )

  /**
    * The key that the calls and sends share while the policy handles an event. `key("refund")` is another one, for a
    * second call to the same provider or a second command to the same instance.
    */
  final protected def key(using @implicitNotFound("key can only be used inside a policy.") job: Policy.Job[N]): CallKey = job.key

  /**
    * Sends `request` with `context`, and returns its reply or its rejection.
    */
  final protected def send[D <: Handler & Singleton, E, A, C](request: Request[D, E, A], context: C)(
    using key: CallKey
  )(
    using @implicitNotFound("send can only be called inside a policy.") job: Policy.Job[N],
    @unused names: Policy.Names[D],
    reads: Model.Reads[request.aggregate.Context, C]
  ): Either[E, A] = job.send(request, reads.context(context), key)

  /**
    * Sends `request` to an aggregate that reads no context.
    */
  final protected def send[D <: Handler & Singleton, E, A](request: Request[D, E, A])(
    using key: CallKey
  )(
    using @implicitNotFound("send can only be called inside a policy.") job: Policy.Job[N],
    @unused names: Policy.Names[D],
    reads: Model.Reads[request.aggregate.Context, Unit]
  ): Either[E, A] = send(request, ())
}

object Policy {

  /**
    * The handling of one event by a policy.
    */
  @implicitNotFound("This can only be called inside a policy whose header names what it uses. The policy gives it a CallKey.")
  trait Job[-N] {
    private[puredomain] def send[E, A](request: Request[?, E, A], context: request.aggregate.Context, key: CallKey): Either[E, A]
    private[puredomain] def key: CallKey
    private[puredomain] def implementation[T](capability: Capability[T]): T

    // When false, the policy only says whether a case matches the event, without running it.
    private[puredomain] def isOpen: Boolean
  }

  /**
    * Evidence that the header of a policy names `C`.
    */
  final class Names[C] @publicInBinary private[puredomain] (private[puredomain] val job: Job[C])
  object Names {
    // A macro, so that the error gives the name of `C` as the header needs it.
    inline given names: [C] => Names[C] = ${ Macros.names[C] }
  }
}
