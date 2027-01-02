package fixtures

import puredomain.*

final case class AccountId(value: String)

object Account extends Aggregate[AccountId, Unit] {
  case class State(balance: Int, open: Boolean) {
    def deposit(amount: Int): State  = copy(balance = balance + amount)
    def withdraw(amount: Int): State = copy(balance = balance - amount)
    def close: State                 = copy(open = false)
  }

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
      ensure(state.open, Closed)
      updateAndGet(_.deposit(amount)).balance
    case Command.Withdraw(amount) =>
      ensure(state.open, Closed)
      // The balance is updated before it is checked, so that a rejection undoes the update.
      update(_.withdraw(amount))
      ensure(state.balance >= 0, Insufficient(id, state.balance + amount))
      state.balance
    case Command.Close            => update(_.close)
  }

  def balance(account: Id): Query[Nothing, Int] = query(account) {
    state.balance
  }

  def canWithdraw(account: Id, amount: Int): Query[Closed.type, Boolean] = query(account) {
    ensure(state.open, Closed)
    state.balance >= amount
  }

  def statement(account: Id): Query[Nothing, String] = query(account) {
    s"${id.value}: ${state.balance}"
  }

  val all = queryAll(state.balance)
}

val Bank = Model(Account)
