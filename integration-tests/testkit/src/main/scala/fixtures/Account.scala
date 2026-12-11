package fixtures

import purelogic.*

import crucible.{Aggregate, Model, Queries}

final case class AccountId(value: String)

/**
  * A bank account, whose commands are refused with a rejection or reply, and whose queries read its balance.
  */
object Account extends Aggregate with Queries {
  type Id = AccountId

  case class State(balance: Int, open: Boolean)

  case class Insufficient(account: AccountId, balance: Int)
  case object Closed

  enum Command[+E, +A] extends crucible.Command[E, A] {
    case Deposit(amount: Int)  extends Command[Closed.type, Int]
    case Withdraw(amount: Int) extends Command[Insufficient | Closed.type, Int]
    case Close                 extends Command[Nothing, Unit]
  }

  enum Query[+E, +A] extends crucible.Query[E, A] {
    case Balance                  extends Query[Nothing, Int]
    case CanWithdraw(amount: Int) extends Query[Closed.type, Boolean]
    case Statement                extends Query[Nothing, String]
  }

  def initial: State = State(0, open = true)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Deposit(amount)  =>
      ensure(get.open, Closed)
      updateAndGet(s => s.copy(balance = s.balance + amount)).balance
    case Command.Withdraw(amount) =>
      ensure(get.open, Closed)
      // The balance is updated before it is checked, so that a rejection undoes the update.
      val balance = updateAndGet(s => s.copy(balance = s.balance - amount)).balance
      ensure(balance >= 0, Insufficient(id, balance + amount))
      balance
    case Command.Close            => update(_.copy(open = false))
  }

  def read[E, A](query: Query[E, A]): Read[E, A] = query match {
    case Query.Balance             => get.balance
    case Query.CanWithdraw(amount) =>
      ensure(get.open, Closed)
      get.balance >= amount
    case Query.Statement           => s"${id.value}: ${get.balance}"
  }
}

/**
  * A model that doesn't declare its context.
  */
object Bank extends Model {
  def aggregates = List(Account)
}
