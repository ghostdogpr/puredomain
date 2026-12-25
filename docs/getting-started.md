# Getting started

Alice has 10 in her account and asks to withdraw 20. Here's how you write the withdrawal rule in Scala with PureDomain.

```scala
case Command.Withdraw(amount) =>
  mustBePositive(amount)
  ensure(state.balance >= amount, Insufficient(state.balance))
  update(_.withdraw(amount))
  state.balance
```

The amount is positive, but the balance is too low. The bank rejects the withdrawal with `Insufficient(10)` and leaves Alice's money in her account. If she asks for 3 instead, both checks pass and she gets her new balance of 7.

**Can you overdraw an account without making a withdrawal?** We'll build a bank account and test Alice's example. Then we'll introduce a bug that slips past that test and let PureDomain find it.

## Set up the project

You'll need Scala 3.9 or later and JDK 21 or later. We'll use Scala CLI through the `scala` command. Create an empty directory for the files. You can follow along or copy the [complete example](#the-complete-example).

Save this as `project.scala`.

```scala
//> using scala 3.10.1
//> using dep com.github.ghostdogpr::puredomain-runtime:@VERSION@
//> using test.dep com.github.ghostdogpr::puredomain-testkit:@VERSION@
//> using test.dep org.scalameta::munit:1.3.7
```

::: details Using sbt?
Use the following settings in `build.sbt` instead of `project.scala`.

```scala ignore
scalaVersion := "3.10.1"

libraryDependencies ++= Seq(
  "com.github.ghostdogpr" %% "puredomain-runtime" % "@VERSION@",
  "com.github.ghostdogpr" %% "puredomain-testkit" % "@VERSION@" % Test,
  "org.scalameta"         %% "munit"            % "1.3.7"     % Test
)
```

Put `Account.scala` and `BankApp.scala` in `src/main/scala` and `BankSpec.test.scala` in `src/test/scala`. Use `sbt test` and `sbt run` in place of the Scala CLI commands below.
:::

## Write the rules

An account keeps its own balance and decides which requests to accept. We call this an **aggregate**. Create `Account.scala` with the following code.

```scala
import scala.language.experimental.safe

import puredomain.*

case class AccountId(value: String)

object Account extends Aggregate[AccountId, Unit] {
  case class State(balance: BigInt) {
    def deposit(amount: Int): State  = State(balance + amount)
    def withdraw(amount: Int): State = State(balance - amount)
  }

  def initial: State = State(0)

  // Add the commands, rules and invariant here.
}
```

Each `AccountId` identifies a separate account. Its **state** is the balance, which starts at zero. The second type in `Aggregate[AccountId, Unit]` is for extra information the application supplies with each request, such as the customer making it. We don't need any here, so we use `Unit`.

### What can Alice ask for?

Alice can deposit or withdraw money. Each request is a **command**. Replace the comment inside `Account` with these definitions.

```scala
  case class InvalidAmount(amount: Int)
  case class Insufficient(balance: BigInt)

  enum Command[+E, +A] {
    case Deposit(amount: Int)
        extends Command[InvalidAmount, BigInt]
    case Withdraw(amount: Int)
        extends Command[InvalidAmount | Insufficient, BigInt]
  }
```

In `Command[E, A]`, `E` lists the reasons the bank can reject the command and `A` is the reply on success. Both commands reject invalid amounts and return the new balance on success. Only a withdrawal can fail for lack of funds.

The compiler enforces that distinction. If you try to reject a deposit with `Insufficient`, the code won't compile.

### How does the account decide?

Add `handle` and `mustBePositive` inside `Account`. Here's the withdrawal rule again, alongside the rule for deposits.

```scala
  def handle[E, A](cmd: Command[E, A]): Decide[E, A] = cmd match {
    case Command.Deposit(amount) =>
      mustBePositive(amount)
      update(_.deposit(amount))
      state.balance
    case Command.Withdraw(amount) =>
      mustBePositive(amount)
      ensure(state.balance >= amount, Insufficient(state.balance))
      update(_.withdraw(amount))
      state.balance
  }

  private def mustBePositive(amount: Int): Rule[InvalidAmount] =
    ensure(amount > 0, InvalidAmount(amount))
```

Both commands share a `Rule` called `mustBePositive`. If an `ensure` fails, the command stops and leaves the account unchanged. Otherwise, `update` changes the state and the last line reads the new balance.

### No side effects

Suppose you ask a coding agent to log each successful withdrawal. It adds `println(state.balance)` just after `update`. The first import in `Account.scala` turns on Scala's safe mode, so the compiler rejects that change.

```text
Cannot refer to method println in object Predef
from safe code since it is tagged @rejectSafe
```

You can try it with `scala compile .` (or `sbt compile`). Remove the `println` before continuing.

Imagine two requests to withdraw 7 arrive at the same time. Both might see Alice's balance of 10. When the first withdrawal goes through, PureDomain can retry the second against the new balance of 3 and reject it. A `println` inside `handle` could have logged two successful withdrawals.

We'll print the result in the application once we know which commands succeeded.

Safe mode also keeps file access, database calls and mutable collections out of your rules. It's optional, but we recommend enabling it.

## Check the balance

The bank has a rule that applies to every command, including any we add later. **The balance must never be negative.** A condition that must always hold is an **invariant**. Add it inside `Account`.

```scala
  override val invariants = List(
    onState("the balance is never negative")(_.balance >= 0)
  )
```

Outside `Account`, define the **model**. It lists the parts of the business that run together. Our bank only has accounts.

```scala
val Bank = Model(Account)
```

In `BankSpec.test.scala`, write two tests. The first runs Alice's example with `TestRuntime`, which keeps the accounts in memory. Each `send` returns either a rejection (`Left`) or a reply (`Right`). The second asks PureDomain to look for a way to break the invariant.

```scala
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

Run the tests.

```sh
scala test .
```

Both tests should pass. You'll also see a [warning about the state limit](./invariants.md#reading-the-result). Starting at zero, `Bank.check()` tries sample deposits and withdrawals from each balance it reaches. Deposits can keep increasing the balance forever, so the search stops at its limit. The invariant held for every balance it visited.

### Can a deposit overdraw the account?

Remove `mustBePositive(amount)` from the `Deposit` case only and run `scala test .` again. Alice's test still passes. The second test fails and shows how to overdraw the account.

```text
Account AccountId(a) breaks "the balance is never negative" after 1 command:
     State(0)
  1. Deposit(-1) → State(-1)
```

Without that check, a single deposit was enough to overdraw the account. The bank added a negative amount to a balance of zero.

Where did `-1` come from? It's one of the [default samples](./invariants.md#choosing-samples) for an `Int`. PureDomain also tries the smallest and largest `Int` values and looks for amounts where the bank starts or stops accepting a request.

Put `mustBePositive(amount)` back and run the tests again. The testkit checks the invariant. The running application doesn't, so it relies on `handle` to reject negative deposits.

## Run the application

Now we can run the same `Bank` with PureDomain's **runtime**. It stores the accounts and coordinates requests that arrive at the same time.

In the tests, each call to `send` returned an `Either`. With `Runtime`, we need an `Abort` in scope to handle rejections. We can group several calls in one `Abort` block and get a single `Either` for the whole block.

Save this as `BankApp.scala`.

```scala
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

Run the application.

```sh
scala run .
```

You should see two lines.

```text
Left(Insufficient(10))
Right(7)
```

Inside `Abort`, `send` returns the reply directly. The first rejection stops the block and gives us a `Left` with the reason. If every command succeeds, we get a `Right` with the last reply.

Notice the `7`. The rejected withdrawal left Alice's deposit intact. Each command takes effect separately, even when you send several in one `Abort` block.

`Using.resource` closes the runtime when the block ends. The in-memory store goes away when the application stops. You can use Postgres to keep the accounts between runs without changing `Account.scala`.

## The complete example

:::: details Show the files

With Scala CLI, put these four files in an empty directory. Run `scala test .` for the tests and `scala run .` for the application.

::: code-group

```scala [project.scala]
//> using scala 3.10.1
//> using dep com.github.ghostdogpr::puredomain-runtime:@VERSION@
//> using test.dep com.github.ghostdogpr::puredomain-testkit:@VERSION@
//> using test.dep org.scalameta::munit:1.3.7
```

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
      update(_.deposit(amount))
      state.balance
    case Command.Withdraw(amount) =>
      mustBePositive(amount)
      ensure(state.balance >= amount, Insufficient(state.balance))
      update(_.withdraw(amount))
      state.balance
  }

  private def mustBePositive(amount: Int): Rule[InvalidAmount] =
    ensure(amount > 0, InvalidAmount(amount))

  override val invariants = List(
    onState("the balance is never negative")(_.balance >= 0)
  )
}

val Bank = Model(Account)
```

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

:::

::::

## Next steps

- [Why PureDomain?](./why-puredomain.md) uses an online shop to show what you gain with PureDomain and when it's a good fit.
- [Modelling your business](./modelling.md) builds a booking system step by step, including a view and a policy.
