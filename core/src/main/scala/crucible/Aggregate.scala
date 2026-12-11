package crucible

import purelogic.Abort

/**
  * A part of a model that decides the commands of one instance and keeps that instance's state. It is an object whose
  * nested `Id`, `State` and `Command` types fill the type members of the same names:
  * {{{
  * object Account extends Aggregate {
  *   type Id = AccountId
  *   case class State(balance: Int)
  *   case class Insufficient(account: AccountId, balance: Int)
  *   enum Command[+E, +A] extends crucible.Command[E, A] {
  *     case Withdraw(amount: Int) extends Command[Insufficient, Int]
  *   }
  *   def initial = State(0)
  *   def handle[E, A](command: Command[E, A]): Decide[E, A] = ...
  * }
  * }}}
  * Each instance is identified by a value of type `Id`, which the instance reads with `id`. The state is stored, and
  * only its current value is kept. An aggregate that also answers queries extends [[Queries]].
  *
  * Each command comes with the context of the model that lists the aggregate, such as who sends it. An aggregate that
  * reads it declares its type as `Context`, such as `type Context = Customer`, and a model can only list it if the
  * model's context is of that type. An aggregate that doesn't declare it can be listed in any model, and sees the
  * context as a value of a type it knows nothing about.
  */
@caps.assumeSafe
trait Aggregate extends caps.Pure {
  type Id
  type State
  type Command[+E, +A] <: crucible.Command[E, A]
  type Context

  /**
    * What deciding a command can do: read and set the state, refuse the command with one of its rejections, and read
    * its context and the instance's id.
    */
  type Decide[E, A] = (purelogic.State[State], Abort[E], Call[Context, Id]) ?=> A

  /**
    * The state of an instance that has decided no command yet.
    */
  def initial: State

  def handle[E, A](command: Command[E, A]): Decide[E, A]

  /**
    * The context of the command or query being decided or answered.
    */
  final def context(using call: Call[Context, Id]): Context = call.context

  /**
    * The id of the instance that decides the command or answers the query.
    */
  final def id(using call: Call[Context, Id]): Id = call.id
}
