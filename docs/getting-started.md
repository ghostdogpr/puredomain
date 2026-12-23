# Getting started

Crucible is a Scala library for writing and running the rules of a business. You write the rules as pure Scala code. Crucible takes care of storing the data and coordinating requests that arrive at the same time.

Let's build a bank account. Alice deposits 10 and tries to withdraw 20. The bank should refuse, and Alice should still have 10 to spend. We'll run those commands, then see how Crucible can find a bug our test missed.

## Installation

You'll need Scala 3.9 or later and JDK 21 or later. With Scala CLI, create an empty directory and save the following as `project.scala`. Put all the files on this page in that directory.

```scala
//> using scala 3.10.1
//> using dep com.github.ghostdogpr::crucible-runtime:@VERSION@
//> using test.dep com.github.ghostdogpr::crucible-testkit:@VERSION@
//> using test.dep org.scalameta::munit:1.3.7
```

::: details Using sbt?
Use the following settings in `build.sbt` instead of `project.scala`.

```scala ignore
scalaVersion := "3.10.1"

libraryDependencies ++= Seq(
  "com.github.ghostdogpr" %% "crucible-runtime" % "@VERSION@",
  "com.github.ghostdogpr" %% "crucible-testkit" % "@VERSION@" % Test,
  "org.scalameta"         %% "munit"            % "1.3.7"     % Test
)
```

Put `Account.scala` and `BankApp.scala` in `src/main/scala` and `BankSpec.test.scala` in `src/test/scala`. Use `sbt run` and `sbt test` in place of the Scala CLI commands below.
:::

## Write the rules

An account starts with a balance of zero. Deposits and withdrawals must be positive, and a withdrawal can't exceed the balance.

The account keeps its own data and decides which requests to accept. In Crucible, we call that an **aggregate**. The following snippets go in `Account.scala`. You can also copy the [complete example](#the-complete-example), which includes the invariant we'll use in the tests.

### What does an account remember?

Each `AccountId` identifies a separate account. Its **state** is everything we need to remember about it between requests. Here that's just the balance.

```scala
import scala.language.experimental.safe

import crucible.*

case class AccountId(value: String)

object Account extends Aggregate[AccountId, Unit] {
  case class State(balance: BigInt) {
    def deposit(amount: Int): State  = State(balance + amount)
    def withdraw(amount: Int): State = State(balance - amount)
  }

  def initial: State = State(0)

  // The commands and rules go here.
}
```

`initial` is the state of a new account. The second type in `Aggregate[AccountId, Unit]` is the context supplied with each request, such as the customer making it. Our rules don't need any extra information, so we use `Unit`.

### What can Alice ask for?

A request to change the account is a **command**. Inside `Account`, we define two commands and the reasons for refusing them. Both return the new balance on success. Only a withdrawal can be refused for lack of funds.

```scala
case class InvalidAmount(amount: Int)
case class Insufficient(balance: BigInt)

enum Command[+E, +A] {
  case Deposit(amount: Int) extends Command[InvalidAmount, BigInt]
  case Withdraw(amount: Int) extends Command[InvalidAmount | Insufficient, BigInt]
}
```

In `Command[E, A]`, `E` lists the possible reasons for refusal and `A` is the reply on success. The compiler checks that each command can only be refused for the reasons it declares.

### How does the account decide?

`handle` decides what to do with each command. Both cases share a `Rule` called `mustBePositive`.

```scala
def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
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

Follow Alice's withdrawal through `handle`. Her request for 20 passes the first check, but the account only has 10. The second `ensure` refuses the withdrawal with `Insufficient(10)`. A refused command changes nothing.

If Alice asks for 3 instead, both checks pass. `update` changes the state, and the last line reads the new balance, 7.

A **model** lists the parts of the business that run together. Ours only has accounts. We define it outside `Account`.

```scala
val Bank = Model(Account)
```

## Run the application

A **runtime** runs the model and keeps its data in a store. In `BankApp.scala` we use a store in memory. Each call to `send` names the account that should receive the command.

```scala
import scala.util.Using

import Account.Command.*
import crucible.runtime.*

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

With `project.scala`, `Account.scala` and `BankApp.scala` in the same directory, run the application.

```sh
scala run .
```

You should see two lines.

```
Left(Insufficient(10))
Right(7)
```

Inside `Abort`, `send` returns the reply directly. The first refusal stops the block and gives us a `Left` with the reason. If every command succeeds, we get a `Right` with the last reply.

Notice the `7`. The refusal left Alice's deposit intact. Each command takes effect separately, even when you send several in one `Abort` block.

`Using.resource` closes the runtime when the block ends. The in-memory store goes away when the application stops. You can use [Postgres](/runtime) to keep the accounts between runs without changing `Account.scala`.

## Test the account

We want to check what happens to Alice's money. We also want to know whether any sequence of deposits and withdrawals could leave an account overdrawn.

An **invariant** is a condition that must always hold. This one goes inside `Account`, alongside `handle`.

```scala
override val invariants = List(
  onState("the balance is never negative")(_.balance >= 0)
)
```

In `BankSpec.test.scala`, we run the same model with `TestRuntime`. It keeps everything in memory and returns an `Either` from each `send`, so we can check the replies individually.

```scala
import crucible.testkit.*

class BankSpec extends munit.FunSuite {
  import Account.Command.*

  test("a refused withdrawal leaves Alice's deposit intact") {
    val bank = TestRuntime(Bank)
    val alice = AccountId("alice")

    assertEquals(bank.send(Account(alice, Deposit(10))), Right(BigInt(10)))
    val refused = bank.send(Account(alice, Withdraw(20)))
    assertEquals(refused, Left(Account.Insufficient(10)))
    assertEquals(bank.send(Account(alice, Withdraw(3))), Right(BigInt(7)))
  }

  test("the balance is never negative") {
    Bank.check(maxStates = 10_000)
  }
}
```

Run both tests.

```sh
scala test .
```

Both should pass. You'll also see a warning about the limit of 10,000 states.

### What did the second test check?

Alice's test tries one sequence of commands. `Bank.check` looks for a sequence that breaks the invariant. Starting at zero, it tries sample deposits and withdrawals from each balance it reaches.

The balance can grow forever, so we gave the search a limit. The warning means that it stopped with more states to explore. A passing test tells us the invariant held for the states it visited.

Try removing `mustBePositive(amount)` from the `Deposit` case only, then run `scala test .` again. Alice's test still passes. The second test finds a way to overdraw the account without making a withdrawal.

```
Account AccountId(a) breaks "the balance is never negative" after 1 command:
     State(0)
  1. Deposit(-1) → State(-1)
```

Put the check back and run the tests again. The application relies on the rules in `handle` to refuse invalid requests. The testkit checks the invariant to catch mistakes in those rules.

## No side effects

Why did we put the account and the application in separate files? The first import in `Account.scala` turns on Scala's safe mode for that file.

```scala
import scala.language.experimental.safe
```

Safe code can only call other safe code or code marked as safe. The compiler rejects file and database access, mutable collections and casts in your rules. Even a `println` in `handle` is a compile error. The application can still print the result in `BankApp.scala`.

Safe mode is optional. We recommend it for all your rules. In a larger project you can [enable it for a whole module](/project-setup).

Suppose two servers try to withdraw money from Alice's account at the same time. Crucible may run one command again with the updated balance and refuse it the second time. If `handle` sent a confirmation email on the first attempt, Alice would get a receipt for a withdrawal that never went through.

The account can emit an event when it accepts a withdrawal. A [policy](/modelling#how-do-we-send-a-confirmation) can then send the confirmation after the runtime has saved the withdrawal.

## The complete example

:::: details Show the files

With Scala CLI, put these four files in one directory. Run `scala run .` for the application and `scala test .` for the tests.

::: code-group

```scala [project.scala]
//> using scala 3.10.1
//> using dep com.github.ghostdogpr::crucible-runtime:@VERSION@
//> using test.dep com.github.ghostdogpr::crucible-testkit:@VERSION@
//> using test.dep org.scalameta::munit:1.3.7
```

```scala [Account.scala]
import scala.language.experimental.safe

import crucible.*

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
    case Deposit(amount: Int) extends Command[InvalidAmount, BigInt]
    case Withdraw(amount: Int) extends Command[InvalidAmount | Insufficient, BigInt]
  }

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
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

```scala [BankApp.scala]
import scala.util.Using

import Account.Command.*
import crucible.runtime.*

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

```scala [BankSpec.test.scala]
import crucible.testkit.*

class BankSpec extends munit.FunSuite {
  import Account.Command.*

  test("a refused withdrawal leaves Alice's deposit intact") {
    val bank = TestRuntime(Bank)
    val alice = AccountId("alice")

    assertEquals(bank.send(Account(alice, Deposit(10))), Right(BigInt(10)))
    val refused = bank.send(Account(alice, Withdraw(20)))
    assertEquals(refused, Left(Account.Insufficient(10)))
    assertEquals(bank.send(Account(alice, Withdraw(3))), Right(BigInt(7)))
  }

  test("the balance is never negative") {
    Bank.check(maxStates = 10_000)
  }
}
```

:::

::::

## Next steps

- [Why Crucible?](/why-crucible) uses an online shop to show what you gain with Crucible and when it's a good fit.
- [Modelling your business](/modelling) builds a booking system step by step, including a view and a policy.
