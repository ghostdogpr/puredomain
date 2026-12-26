package puredomain

import java.time.Instant

import scala.annotation.implicitNotFound
import scala.language.experimental.safe

import purelogic.Abort

import puredomain.internal.{Fields, Handler, Macros}

/**
  * A command that several instances decide at once. Its header names their aggregates:
  * {{{
  * object Transfer extends Transaction(Account) {
  *   case class Command(from: AccountId, to: AccountId, amount: Int)
  *   type Error = SameAccount | Insufficient
  *   type Reply = Int
  *
  *   def handle(command: Command) = command match {
  *     case Command(from, to, amount) =>
  *       ensure(from != to, SameAccount(from))
  *       Account(to).handle(Deposit(amount))
  *       Account(from).handle(Withdraw(amount))
  *   }
  * }
  * }}}
  * A caller sends it as `Transfer(alice, bob, 20)`, with the fields of `Command`. Everything that it changes is saved
  * together. A rejected transaction changes nothing, emits nothing and schedules nothing.
  *
  * `Account(from)` is an instance, which can `handle` the commands of its aggregate, read its `state`, and `ensure` a rule
  * of its aggregate. Each one sees what the earlier commands changed.
  */
trait Transaction[G >: Aggregate[Nothing, Nothing] & Singleton <: Decider & Singleton](private[puredomain] val header: G*) extends Handler {

  // As in a policy, an empty header would allow everything without the lower bound of `G`.

  final type Id      = Unit
  final type Context = Unit

  /**
    * What a caller sends, as a case class.
    */
  type Command

  /**
    * The rejections, which are `Nothing` if there are none.
    */
  type Error

  /**
    * What an accepted command returns.
    */
  type Reply

  final type AnyCommand = Command

  /**
    * The result type of a method that `handle` uses, which returns an `A` or rejects with an `E`. It can read and change
    * the instances.
    */
  final type Decide[+E, +A] = (Transaction.Scope[G], Abort[E]) ?-> A

  private[puredomain] trait RequestDecision[+E, +A] extends caps.Pure { def decide: Decide[E, A] }

  /**
    * Decides `command`.
    */
  def handle(command: Command): Decide[Error, Reply]

  /**
    * The request that sends the command with these fields, as in `Transfer(alice, bob, 20)`.
    */
  final def apply[V](using fields: Fields[Command, V])(values: V): Request[this.type, Error, Reply] = {
    val sent = fields.make(values)
    new Request(this)((), sent, new RequestDecision { def decide: Decide[Error, Reply] = handle(sent) })
  }

  /**
    * The time at which the command is handled, to the millisecond, which is the same for all the instances.
    */
  final protected def now(using @implicitNotFound(Transaction.outside) scope: Transaction.Scope[?]): Instant = scope.now

  /**
    * Makes a rejection that `Error` doesn't list a compile error.
    */
  inline given unlisted: [E] => Abort[E] = ${ Macros.unlisted[E] }

  // Exported so that user code doesn't import PureLogic.
  export purelogic.Abort.{ensure, ensureNot, fail}
  export purelogic.syntax.orFail
}

object Transaction {

  /**
    * What `handle` needs to open instances of the aggregates `G`.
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
