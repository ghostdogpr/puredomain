# Getting started

Alice deposits 10 in her account and asks to withdraw 20. The bank turns her down. When she asks for 3 instead, the bank pays her and leaves 7 in her account.

We'll write the rules for deposits and withdrawals, then test Alice's example. Can a deposit ever make the balance negative? We'll ask PureDomain to find out.

## Set up the project

Use [Scala CLI](https://scala-cli.virtuslab.org/) with JDK 21 or later. Create a directory for the example and save the following settings as `project.scala`. Run the commands on this page from that directory.

::: code-group

```scala [project.scala]
//> using scala 3.10.1
//> using dep com.github.ghostdogpr::puredomain-runtime:@VERSION@
//> using test.dep com.github.ghostdogpr::puredomain-testkit:@VERSION@
//> using test.dep org.scalameta::munit:1.3.7
```

```scala ignore [build.sbt]
scalaVersion := "3.10.1"

libraryDependencies ++= Seq(
  "com.github.ghostdogpr" %% "puredomain-runtime" % "@VERSION@",
  "com.github.ghostdogpr" %% "puredomain-testkit" % "@VERSION@" % Test,
  "org.scalameta"         %% "munit"            % "1.3.7"     % Test
)
```

:::

## Write the rules

An account is an [aggregate](./aggregates.md). It keeps a balance and decides whether to accept each deposit or withdrawal.

Here's the outline of the account. You'll find the [complete file](#the-complete-account) below the rules.

```scala
case class AccountId(value: String)

object Account extends Aggregate[AccountId, Unit] {
  case class State(balance: BigInt) {
    def deposit(amount: Int): State  = State(balance + amount)
    def withdraw(amount: Int): State = State(balance - amount)
  }

  def initial: State = State(0)

  // What can each command return?
  // How does the account decide?
  // What must always be true?
}

val Bank = Model(Account)
```

Each `AccountId` identifies a separate account with a starting balance of zero. `Unit` means the caller supplies no extra [context](./aggregates.md#identity-and-context). The last line defines the `Bank` model we'll use in tests and in the application.

### What can each command return?

In `Command[E, A]`, `E` lists the reasons for rejection and `A` is the reply type.

```scala
enum Command[+E, +A] {
  case Deposit(amount: Int)
      extends Command[InvalidAmount, BigInt]
  case Withdraw(amount: Int)
      extends Command[InvalidAmount | Insufficient, BigInt]
}
```

Both commands reject invalid amounts and return the new balance on success. Only a withdrawal can fail for lack of funds. The compiler catches a deposit rule that tries to reject a request with `Insufficient`.

### How does the account decide?

When Alice asks to withdraw money, the account's `handle` method runs this case.

```scala
case Command.Withdraw(amount) =>
  mustBePositive(amount)
  ensure(state.balance >= amount, Insufficient(state.balance))
  updateAndGet(_.withdraw(amount)).balance
```

For `Withdraw(20)`, the amount is positive but the balance is too low. The `ensure` check stops the command and Alice gets `Insufficient(10)`. For `Withdraw(3)`, both checks pass. `updateAndGet` returns the updated state, so `.balance` gives the new balance of 7.

::: info Why enable Scala's safe mode?
Suppose `handle` calls a payment service to pay Alice. If another server saves a deposit first, the runtime [repeats the decision](./runtime.md#concurrent-commands) with the new balance. Alice could receive two payments for one withdrawal.

With `import scala.language.experimental.safe`, the compiler rejects calls to Java's `HttpClient` inside the rule. For a payout, emit an event and let a [policy](./policies.md#retries) call the service after the runtime saves the withdrawal. Pass an idempotency key so the service can recognise a retry.
:::

### What must always be true?

Whatever sequence of deposits and withdrawals Alice makes, her balance must never go below zero. We can state that rule as an [invariant](./invariants.md) on the account.

```scala
override val invariants = List(
  onState("the balance is never negative")(_.balance >= 0)
)
```

## The complete account

Save the following code as `Account.scala` alongside `project.scala`.

```scala [Account.scala]
import scala.language.experimental.safe

import puredomain.*

case class AccountId(value: String)

object Account extends Aggregate[AccountId, Unit] {
  case class State(balance: BigInt) {
    def deposit(amount: Int): State  = State(balance + amount)
    def withdraw(amount: Int): State = State(balance - amount)
  }

  def initial: State = State(0)

  case class InvalidAmount(amount: Int)
  case class Insufficient(balance: BigInt)

  enum Command[+E, +A] {
    case Deposit(amount: Int)
        extends Command[InvalidAmount, BigInt]
    case Withdraw(amount: Int)
        extends Command[InvalidAmount | Insufficient, BigInt]
  }

  def handle[E, A](cmd: Command[E, A]): Decide[E, A] = cmd match {
    case Command.Deposit(amount) =>
      mustBePositive(amount)
      updateAndGet(_.deposit(amount)).balance
    case Command.Withdraw(amount) =>
      mustBePositive(amount)
      ensure(state.balance >= amount, Insufficient(state.balance))
      updateAndGet(_.withdraw(amount)).balance
  }

  private def mustBePositive(amount: Int): Rule[InvalidAmount] =
    ensure(amount > 0, InvalidAmount(amount))

  override val invariants = List(
    onState("the balance is never negative")(_.balance >= 0)
  )
}

val Bank = Model(Account)
```

## Check the balance

Save the tests as `BankSpec.test.scala`. The first runs Alice's requests in memory. Each call to `send` returns a reply in `Right` or a rejection in `Left`.

```scala [BankSpec.test.scala]
import puredomain.testkit.*

class BankSpec extends munit.FunSuite {
  import Account.Command.*

  test("a rejected withdrawal leaves Alice's deposit intact") {
    val bank = TestRuntime(Bank)
    val alice = AccountId("alice")

    val deposited = bank.send(Account(alice, Deposit(10)))
    assertEquals(deposited, Right(BigInt(10)))
    val rejected = bank.send(Account(alice, Withdraw(20)))
    assertEquals(rejected, Left(Account.Insufficient(10)))
    val withdrawn = bank.send(Account(alice, Withdraw(3)))
    assertEquals(withdrawn, Right(BigInt(7)))
  }

  test("the balance is never negative") {
    Bank.check()
  }
}
```

Run both tests.

```sh
scala test .
```

Both tests should pass. In the second test, `Bank.check()` tries sample commands at each balance it reaches and checks the invariant. Deposits can keep increasing the balance forever, so expect a [warning when the search reaches its limit](./invariants.md#reading-the-result).

## Find a bug the example missed

Remove `mustBePositive(amount)` from the `Deposit` case only. Run `scala test .` again. Alice's test still passes, but the second test reports a way to overdraw the account.

```text
Account AccountId(a) breaks "the balance is never negative" after 1 command:
     State(0)
  1. Deposit(-1) → State(-1)
```

The testkit tried a [negative sample](./invariants.md#choosing-samples) on an empty account. Restore the check and run the tests again. Only the testkit checks invariants. The application relies on `handle` to reject negative deposits.

## Run the application

Save this as `BankApp.scala`. It runs the same model with an in-memory store.

```scala [BankApp.scala]
import scala.util.Using

import Account.Command.*
import puredomain.runtime.*

@main def run(): Unit =
  Using.resource(Runtime(Bank, Store.inMemory())) { bank =>
    val alice = AccountId("alice")
    val result = Abort {
      bank.send(Account(alice, Deposit(10)))
      bank.send(Account(alice, Withdraw(20)))
    }
    println(result)
    println(Abort(bank.send(Account(alice, Withdraw(3)))))
  }
```

Run the program.

```sh
scala run .
```

You should see two lines.

```text
Left(Insufficient(10))
Right(7)
```

Inside `Abort`, each `send` returns its reply directly. The first rejection stops the block and gives you a `Left`. Each command takes effect separately, so the deposit still stands. The second block succeeds and returns the new balance in a `Right`.

`Using.resource` closes the runtime when the block ends. The in-memory store lasts only for this run.

Next, [set up an sbt project](./project-setup.md) to keep the account rules and the application in separate modules.
