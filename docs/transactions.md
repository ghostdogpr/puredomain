# Transactions

Use a transaction when several instances must change together. A transfer between accounts must debit Alice and credit Bob in one operation. If either account rejects its command, neither balance changes.

For a change to one instance, use an [aggregate command](./aggregates.md#handling-a-command). For work that can happen after a command succeeds, such as sending a confirmation, use a [policy](./policies.md).

## Define a transfer

In the [bank example](./getting-started.md#write-the-rules), replace `val Bank = Model(Account)` at the end of `Account.scala` with this code.

```scala ignore
case class SameAccount(account: AccountId)

object Transfer extends Transaction(Account) {
  import Account.Command.*

  case class Command(from: AccountId, to: AccountId, amount: Int)
  type Error = SameAccount | Account.InvalidAmount | Account.Insufficient
  type Reply = BigInt

  def handle(command: Command) = command match {
    case Command(from, to, amount) =>
      ensure(from != to, SameAccount(from))
      val (payer, payee) = (Account(from), Account(to))
      val left = payer.handle(Withdraw(amount))
      payee.handle(Deposit(amount))
      left
  }
}

val Bank = Model(Account, Transfer)
```

The header lists the aggregates the transaction can use. It can open several instances of each one. The compiler checks that `Error` covers every rejection, including `NotAllowed` for a state machine.

Only an account's own commands can change its balance. Each call to `handle` sees earlier changes in the transaction. You can read `payer.state.balance` and check an [aggregate rule](./aggregates.md#reusable-rules) with `payer.ensure(rule)`. For an aggregate that requires [context](./aggregates.md#identity-and-context), pass it as a second argument to `handle` or `ensure`.

PureDomain saves all the changes together, including events and scheduled commands. A rejection discards them all.

## Send the transaction

Pass the fields of `Command` to `Transfer`. In `BankApp.scala`, insert this call just after `println(result)`. Alice still has 10 at that point. The transfer prints `Right(6)`, her remaining balance. The final withdrawal now prints `Right(3)`.

```scala ignore
println(Abort {
  bank.send(Transfer(alice, AccountId("bob"), 4), id = "req-7")
})
```

While the store [keeps the outcome](./runtime.md#retrying-a-request), retrying with the same id and arguments returns that result without paying Bob twice.

## Test both balances

Add this test to `BankSpec`. [TestRuntime](./test-runtime.md#sending-commands) checks the account's invariants after each accepted command. `Bank.check()` explores individual accounts and skips transactions.

```scala ignore
test("a rejected transfer leaves both balances unchanged") {
  val bank = TestRuntime(Bank)
  val alice = AccountId("alice")
  val bob = AccountId("bob")
  bank.send(Account(alice, Deposit(10)))

  assertEquals(bank.send(Transfer(alice, bob, 4)), Right(BigInt(6)))
  assertEquals(bank.send(Transfer(alice, bob, 7)), Left(Account.Insufficient(6)))
  assertEquals(bank.state(Account, alice).balance, BigInt(6))
  assertEquals(bank.state(Account, bob).balance, BigInt(4))
}
```
