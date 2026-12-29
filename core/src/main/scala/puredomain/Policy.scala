package puredomain

import scala.annotation.{implicitNotFound, publicInBinary, unused}
import scala.language.experimental.safe

import puredomain.internal.{Handler, Macros}

/**
  * A policy reacts to events by calling capabilities and sending commands. List the capabilities, aggregates and
  * transactions it uses in its header.
  *
  * After a failure or restart, the runtime may retry the event from the beginning with the same [[CallKey]]. Send the
  * same commands in the same order so the runtime can recognize duplicates.
  */
trait Policy[N >: Capability[Nothing] & Singleton <: (Capability[?] | Handler) & Singleton](private[puredomain] val header: N*) extends Subscriber {

  // Without its lower bound, `N` would be its upper bound for an empty header, which would then allow everything.

  final type Source = Subscriber.Source[Policy.Job[N] -> Boolean]

  /**
    * A helper returning `Handling[A]` can call the policy's capabilities and send commands.
    */
  final protected type Handling[A] = Policy.Job[N] ?-> A

  /**
    * Controls how often and how soon the runtime retries a failed event.
    */
  val retries: Retries = Retries.default

  /**
    * Limits how many events the policy can handle at once in each runtime.
    */
  val parallelism: Int = 16

  /**
    * Handles events after the last attempt fails or is interrupted. Earlier effects remain. This handler can run more
    * than once. Unhandled events become dead letters.
    */
  def onFailure: Subscriber.Sources[Source] = new Subscriber.Sources(Nil)

  /**
    * Matches the instance id and event. Guards can run before the policy handles the event, so they must not call
    * capabilities or send commands. The runtime ignores the result of a final `send`.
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
    * Calls for the same event share this key. Use a suffix such as `key("second")` to distinguish operations.
    */
  final protected def key(using @implicitNotFound("key can only be used inside a policy.") job: Policy.Job[N]): CallKey = job.key

  /**
    * Sends `request` with `context`, and returns its reply or its rejection.
    */
  final protected def send[D <: Handler & Singleton, E, A, C](request: Request[D, E, A], context: C)(
    using @implicitNotFound("send can only be called inside a policy.") job: Policy.Job[N],
    @unused names: Policy.Names[D],
    reads: Model.Reads[request.aggregate.Context, C]
  ): Either[E, A] = job.send(request, reads.context(context))

  /**
    * Sends a request that needs no context.
    */
  final protected def send[D <: Handler & Singleton, E, A](request: Request[D, E, A])(
    using @implicitNotFound("send can only be called inside a policy.") job: Policy.Job[N],
    @unused names: Policy.Names[D],
    reads: Model.Reads[request.aggregate.Context, Unit]
  ): Either[E, A] = send(request, ())
}

object Policy {

  /**
    * Provides access to the capabilities and commands declared by the policy while it handles one event.
    */
  @implicitNotFound("This can only be called inside a policy whose header names what it uses. The policy gives it a CallKey.")
  trait Job[-N] {
    private[puredomain] def send[E, A](request: Request[?, E, A], context: request.aggregate.Context): Either[E, A]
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
    inline given names: [C] => Names[C] = ${ Macros.names[C] }
  }
}
