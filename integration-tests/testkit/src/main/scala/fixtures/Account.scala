package fixtures

import purelogic.*

import crucible.{Aggregate, Model}

final case class AccountId(value: String)

object Account extends Aggregate[AccountId, Any] {
  case class State(balance: Int, open: Boolean)

  case class Insufficient(account: AccountId, balance: Int)
  case object Closed

  enum Command[+E, +A] {
    case Deposit(amount: Int)  extends Command[Closed.type, Int]
    case Withdraw(amount: Int) extends Command[Insufficient | Closed.type, Int]
    case Close                 extends Command[Nothing, Unit]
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

  def balance(account: Id): Query[Nothing, Int] = query(account) {
    get.balance
  }

  def canWithdraw(account: Id, amount: Int): Query[Closed.type, Boolean] = query(account) {
    ensure(get.open, Closed)
    get.balance >= amount
  }

  def statement(account: Id): Query[Nothing, String] = query(account) {
    s"${id.value}: ${get.balance}"
  }
}

val Bank = Model[Unit](Account)
