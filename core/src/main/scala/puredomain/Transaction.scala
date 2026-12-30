package puredomain

import java.time.Instant

import scala.annotation.implicitNotFound
import scala.language.experimental.safe

import purelogic.Abort

import puredomain.internal.{Fields, Handler, Macros}

/**
  * A transaction runs commands on instances of the aggregates named in its header. Each command sees earlier changes.
  * The runtime saves all changes, events and scheduled commands together or discards them all on rejection.
  */
trait Transaction[G >: Aggregate[Nothing, Nothing] & Singleton <: Decider & Singleton](private[puredomain] val header: G*) extends Handler {

  // As in a policy, an empty header would allow everything without the lower bound of `G`.

  final type Id      = Unit
  final type Context = Unit

  /**
    * Define the transaction input as a case class with at least one field.
    */
  type Command

  /**
    * List all possible rejections as a union. Use `Nothing` if the transaction cannot reject.
    */
  type Error

  /**
    * The caller receives this result if the transaction succeeds.
    */
  type Reply

  final type AnyCommand = Command

  /**
    * A transaction helper can access the participating instances and return an `A` or reject with an `E`.
    */
  final type Decide[+E, +A] = (Transaction.Scope[G], Abort[E]) ?-> A

  private[puredomain] trait RequestDecision[+E, +A] extends caps.Pure { def decide: Decide[E, A] }

  /**
    * Defines the transaction. Open an instance with its id, as in `Account(from)`, to read its `state`, check a rule
    * with `ensure` or run a command with `handle`.
    */
  def handle(command: Command): Decide[Error, Reply]

  /**
    * Builds a request from the fields of `Command`, as in `Transfer(alice, bob, 20)`.
    */
  final def apply[V](using fields: Fields[Command, V])(values: V): Request[this.type, Error, Reply] = {
    val sent = fields.make(values)
    new Request(this)((), sent, new RequestDecision { def decide: Decide[Error, Reply] = handle(sent) })
  }

  /**
    * All instances in the transaction share this time, measured in milliseconds.
    */
  final protected def now(using @implicitNotFound(Transaction.outside) scope: Transaction.Scope[?]): Instant = scope.now

  /**
    * Reports a compile error for rejections missing from `Error`.
    */
  inline given unlisted: [E] => Abort[E] = ${ Macros.unlisted[E]("the Error of this transaction") }

  export purelogic.Abort.{ensure, ensureNot, fail}
  export purelogic.syntax.orFail
}

object Transaction {

  /**
    * Restricts the transaction to the aggregates named in its header.
    */
  @implicitNotFound(Transaction.outside)
  trait Scope[-G] extends caps.SharedCapability {
    private[puredomain] def now: Instant

    // The same id always gives the same instance.
    private[puredomain] def open(aggregate: Decider)(id: aggregate.Id): aggregate.RuntimeInstance
  }

  final private[puredomain] val outside = "This can only be called inside a transaction."

  final private[puredomain] val unnamed =
    "This is an instance, which can only be used inside a transaction whose header names its aggregate."
}
