# Getting started

Crucible is a Scala library for writing the rules of a business as plain, pure code, and for running them. The rules only say what the business accepts, what it refuses and what changes. A runtime takes care of storing the data.

## Installation

Crucible requires Scala 3.9 or later, and JDK 21 or later.

::: code-group

```scala [Scala CLI]
//> using dep com.github.ghostdogpr::crucible-runtime:@VERSION@
//> using test.dep com.github.ghostdogpr::crucible-testkit:@VERSION@
```

```scala ignore [sbt]
libraryDependencies ++= Seq(
  "com.github.ghostdogpr" %% "crucible-runtime" % "@VERSION@",
  "com.github.ghostdogpr" %% "crucible-testkit" % "@VERSION@" % Test
)
```

:::

This is enough to start. [Project setup](/project-setup) explains how to split a larger project into modules, and what to add for Postgres.

## The rules of a bank account

Our bank account accepts deposits and withdrawals. The amount must be positive, and you can't withdraw more than the balance.

### State

An **aggregate** is a part of the business that has its own data and rules, such as an account, an order or a booking. Each account has an id and a state:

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

  // The commands and the rules, which are shown below.
}
```

`initial` is the state of an account that nobody has used yet. The second type parameter of `Aggregate` is the **context** that comes with each request, such as the customer who sends it. Our rules don't need one, so it is `Unit`.

### Commands

A **command** is a request to change an account. In `Command[E, A]`, `E` is the type of the possible refusals, and `A` is the type of the reply:

```scala
case class InvalidAmount(amount: Int)
case class Insufficient(balance: BigInt)

enum Command[+E, +A] {
  case Deposit(amount: Int) extends Command[InvalidAmount, BigInt]
  case Withdraw(amount: Int) extends Command[InvalidAmount | Insufficient, BigInt]
}
```

Both commands reply with the new balance.

### Rules

`handle` decides what each command does to the account that receives it:

```scala
def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
  case Command.Deposit(amount)  =>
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

- `ensure` refuses the command if its condition is false. A command that is refused changes nothing.
- `state` is the current state of the account.
- `update` computes a new state, which `state` returns from then on. The runtime saves it if the command is accepted.
- The last expression is the reply.

A check that several commands use, such as `mustBePositive`, is a `Rule`. The compiler verifies that a command is only refused for the reasons in its type.

### Model

A **model** lists the parts of the business that run together. Ours only has accounts:

```scala
val Bank = Model(Account)
```

## No side effects

`import scala.language.experimental.safe` turns on Scala's safe mode. It is optional, but we recommend it for all your rules. Code in this mode can only call code that was also compiled in it, or that is marked as safe. In safe mode, the compiler refuses:

- printing, reading a file, and calling a database or another service
- mutable collections
- casts

For example, this is the error for a `println` in `handle`:

```
Cannot refer to method println in object Predef from safe code
since it is tagged @rejectSafe
```

This makes a rule easier to read and to test, since it has no hidden call to a database or another service. It also matters when the rules run. When two servers change the same account at the same time, Crucible may run one of the commands again with the updated balance. If the rule sent an email, the customer could receive it twice.

## Tests

`TestRuntime` runs a model in memory. `send` returns the reply in a `Right`, or the reason for the refusal in a `Left`:

```scala
test("alice can't withdraw more than she has") {
  val bank     = TestRuntime(Bank)
  val deposit  = bank.send(Account(alice, Deposit(10)))
  val withdraw = bank.send(Account(alice, Withdraw(20)))
  assertEquals(deposit, Right(BigInt(10)))
  assertEquals(withdraw, Left(Insufficient(10)))
}
```

## Invariants

A test like this one only covers the cases that you think of. An aggregate can also state something that must be true at any time, which is called an **invariant**:

```scala
override val invariants = List(
  onState("the balance is never negative")(_.balance >= 0)
)
```

`check` generates sample commands and tries sequences of them, up to a limit, looking for a state that breaks an invariant:

```scala
test("the bank follows its rules") {
  Bank.check()
}
```

Suppose that `Withdraw` didn't compare the amount with the balance. The test would fail with the shortest way to break the invariant:

```
Account AccountId(a) breaks "the balance is never negative" after 1 command:
     State(0)
  1. Withdraw(1) → State(-1)
```

::: info
With the correct rules, `check` finds no problem and prints a warning, because it stops at its limit of two million states. A balance can always grow, so there are always more states to try. The [Invariants](/invariants) page explains how to choose what it tries.
:::

## Application

An application runs the model on a store, which is where the data is kept:

```scala
@main def run(): Unit =
  Using.resource(Runtime(Bank, Store.inMemory())) { bank =>
    val alice = AccountId("alice")
    val result = Abort {
      bank.send(Account(alice, Deposit(10)))
      bank.send(Account(alice, Withdraw(20)))
    }
    println(result) // Left(Insufficient(10))
  }
```

Inside `Abort`, `send` returns the reply directly, so you can write several commands one after the other. The block stops at the first command that is refused. Its result is an `Either`, with the reason for the refusal or the last reply. The deposit still counts here, so Alice's balance is 10.

::: warning
This store keeps the accounts in memory, so they are gone when the application stops. The [Runtime](/runtime) page shows how to keep them in Postgres, with the same rules.
:::

## The complete example

:::: details Show the files

With Scala CLI, these files go in one directory. `scala test .` runs the tests, and `scala run .` runs the application.

::: code-group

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
    case Command.Deposit(amount)  =>
      mustBePositive(amount)
      update(_.deposit(amount))
      state.balance
    case Command.Withdraw(amount) =>
      mustBePositive(amount)
      ensure(state.balance >= amount, Insufficient(state.balance))
      update(_.withdraw(amount))
      state.balance
  }

  override val invariants = List(
    onState("the balance is never negative")(_.balance >= 0)
  )

  private def mustBePositive(amount: Int): Rule[InvalidAmount] =
    ensure(amount > 0, InvalidAmount(amount))
}

val Bank = Model(Account)
```

```scala [BankSpec.test.scala]
import crucible.testkit.*

class BankSpec extends munit.FunSuite {
  import Account.Command.*
  import Account.Insufficient

  private val alice = AccountId("alice")

  test("alice can't withdraw more than she has") {
    val bank     = TestRuntime(Bank)
    val deposit  = bank.send(Account(alice, Deposit(10)))
    val withdraw = bank.send(Account(alice, Withdraw(20)))
    assertEquals(deposit, Right(BigInt(10)))
    assertEquals(withdraw, Left(Insufficient(10)))
  }

  test("the bank follows its rules") {
    Bank.check()
  }
}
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
    println(result) // Left(Insufficient(10))
  }
```

```scala [project.scala]
//> using scala 3.10.1
//> using dep com.github.ghostdogpr::crucible-runtime:@VERSION@
//> using test.dep com.github.ghostdogpr::crucible-testkit:@VERSION@
//> using test.dep org.scalameta::munit:1.3.7
```

:::

::::

## Next steps

- [Why Crucible?](/why-crucible) explains what you gain by writing your rules this way, and when you don't need it.
- [Modelling your business](/modelling) starts from a small problem and turns it into code, step by step.
- [Aggregates](/aggregates) goes through everything that you can write in `handle`.
