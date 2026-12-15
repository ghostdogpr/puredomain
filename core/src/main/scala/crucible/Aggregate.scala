package crucible

import scala.language.experimental.safe

/**
  * A part of a model that decides the commands of each instance and keeps its state. It is an object whose header
  * names the type of its ids, `I`, and of the contexts it reads, `C`. Its nested `State` and `Command` types fill the
  * type members of the same names:
  * {{{
  * import purelogic.*
  *
  * object Account extends Aggregate[AccountId, Any] {
  *   case class State(balance: Int)
  *   case class Insufficient(account: AccountId, balance: Int)
  *   enum Command[+E, +A] {
  *     case Withdraw(amount: Int) extends Command[Insufficient, Int]
  *   }
  *   def initial = State(0)
  *   def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
  *     case Command.Withdraw(amount) =>
  *       val balance = get.balance
  *       ensure(balance >= amount, Insufficient(id, balance))
  *       set(State(balance - amount))
  *       balance - amount
  *   }
  *   def balance(account: Id): Query[Nothing, Int] = query(account) {
  *     get.balance
  *   }
  * }
  * }}}
  * An instance reads its id with `id`. Only its current state is kept. A caller sends a command as a [[Request]], such
  * as `Account(alice, Withdraw(20))`, and asks a query that a method builds, such as `Account.balance(alice)`.
  *
  * Each command and query comes with the model's context, such as who sends it, and the aggregate reads it with
  * `context`. A model only lists the aggregate if the model's context is of type `C`, so an aggregate that reads no
  * context declares `Any`.
  */
trait Aggregate[I, C] extends Decider {
  final type Id      = I
  final type Context = C

  /**
    * The commands, as one enum. Each case declares its rejections, a union or `Nothing`, and its reply, so a
    * `Command[E, A]` is rejected with an `E` or replies an `A`:
    * {{{
    * enum Command[+E, +A] {
    *   case Withdraw(amount: Int) extends Command[Insufficient | Closed, Int]
    * }
    * }}}
    */
  type Command[+E, +A]

  final type AnyCommand = Command[Any, Any]

  def handle[E, A](command: Command[E, A]): Decide[E, A]

  /**
    * The request that sends `command` to the instance whose id is `id`, as in `Account(alice, Withdraw(20))`.
    */
  final def apply[E, A](id: Id, command: Command[E, A]): Request[this.type, E, A] = {
    val sent = command
    new Request[this.type, E, A](this)(id) {
      def command: aggregate.AnyCommand  = sent
      def decide: aggregate.Decide[E, A] = handle(sent)
    }
  }

  final private[crucible] def decide(command: AnyCommand): Decide[Any, Any] = handle(command)
}
