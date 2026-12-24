# crucible

[![License](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](https://www.apache.org/licenses/LICENSE-2.0)

crucible is a Scala 3 library for writing the rules of a business as plain, pure code, and for running them.

You describe what each part of the business accepts, refuses and remembers, and what happens next. The code has no database, no thread and no framework in it, so you can read it as the rules themselves and test it in memory. A runtime then keeps the state in a store such as Postgres, coordinates the nodes that share it, and does the work that follows each command in the background.

This is a bank account, with a rule that must always hold:

```scala
package bank

import crucible.*

final case class AccountId(value: String)

object Account extends Aggregate[AccountId, Unit] {
  final case class State(balance: BigInt) {
    def deposit(amount: Int): State  = State(balance + amount)
    def withdraw(amount: Int): State = State(balance - amount)
  }

  final case class InvalidAmount(amount: Int)
  final case class Insufficient(balance: BigInt)

  enum Command[+E, +A] {
    case Deposit(amount: Int)  extends Command[InvalidAmount, BigInt]
    case Withdraw(amount: Int) extends Command[InvalidAmount | Insufficient, BigInt]
  }

  def initial: State = State(0)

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

  private def mustBePositive(amount: Int): Rule[InvalidAmount] = ensure(amount > 0, InvalidAmount(amount))
}

val Bank = Model(Account)
```

A test runs it in memory. `Bank.check()` goes through the states that sequences of sample commands reach, and fails if one of them breaks the rule:

```scala
package bank

import crucible.testkit.*

class BankSpec extends munit.FunSuite {
  import Account.Command.*

  private val alice = AccountId("alice")

  test("alice can't withdraw more than she has") {
    val bank = TestRuntime(Bank)
    assertEquals(bank.send(Account(alice, Deposit(10))), Right(BigInt(10)))
    assertEquals(bank.send(Account(alice, Withdraw(20))), Left(Account.Insufficient(10)))
  }

  test("the bank follows its rules") {
    Bank.check()
  }
}
```

## Setup

crucible requires JDK 21 or later and Scala 3.9 or later. Its first release, 0.1.0, isn't on Maven Central yet.

Write the rules in one module and the application that runs them in another, since only the first one is in safe mode:

```scala
val crucibleVersion = "0.1.0"

ThisBuild / scalaVersion := "3.10.1"

lazy val domain = project
  .in(file("domain"))
  .settings(
    libraryDependencies ++= Seq(
      "com.github.ghostdogpr" %% "crucible-core"    % crucibleVersion,
      "com.github.ghostdogpr" %% "crucible-testkit" % crucibleVersion % Test,
      "org.scalameta"         %% "munit"            % "1.3.7"         % Test
    ),
    // Safe mode, for main code only, since test libraries aren't safe code.
    Compile / scalacOptions += "-language:experimental.safe",
    Test / scalacOptions -= "-language:experimental.safe"
  )

lazy val app = project
  .in(file("app"))
  .dependsOn(domain)
  .settings(
    libraryDependencies ++= Seq(
      "com.github.ghostdogpr" %% "crucible-runtime"  % crucibleVersion,
      "com.github.ghostdogpr" %% "crucible-postgres" % crucibleVersion,
      "com.zaxxer"             % "HikariCP"          % "7.1.0",
      "org.postgresql"         % "postgresql"        % "42.7.15"
    )
  )
```

Safe mode is a mode of the Scala compiler in which code can only use what is known to be safe. A `println`, a mutable collection or a call to a database in your rules is a compile error:

```
Cannot refer to method println in object Predef from safe code since it is tagged @rejectSafe
```

The application calls the outside world, so it is ordinary Scala code without any special option. This one keeps the accounts in memory:

```scala
package bank.app

import scala.util.Using

import bank.*

import crucible.runtime.*

object BankApp {
  def main(args: Array[String]): Unit =
    Using.resource(Runtime(Bank, Store.inMemory())) { bank =>
      println(Abort(bank.send(Account(AccountId("alice"), Account.Command.Deposit(10)))))
    }
}
```

Everything runs on the JVM. `crucible-core` is also built for Scala.js and Scala Native, so your domain can be shared with them, such as with the page of your application.

## Concepts

The examples below come from the shop in [`examples/domain`](examples/domain/src/main/scala/shop), where customers order items, pay for them and receive them.

### Model

A model lists the parts of one domain: its aggregates and state machines first, then its views and policies. A runtime only reaches what its model lists.

```scala
val Shop = Model(Inventory, Order, Delivery)(Sales, Fulfillment)
```

### Aggregate

An aggregate decides what happens to one kind of thing, such as an order. Each order is an instance with its own id and its own state, and only its commands change that state. Commands sent to the same instance are decided one after the other.

An `Aggregate` changes its state directly with `update`, and the runtime keeps only the current state. `Order` is one.

An `EventSourced` aggregate records events instead, and its state is computed from them, so the runtime keeps all its history. `Inventory` is one: `emit` records an event, and `evolve` gives the state that it leaves.

```scala
def evolve(state: State, event: Event): State = event match {
  case Event.Restocked(quantity)       => state.restock(quantity)
  case Event.Reserved(order, quantity) => state.reserve(order, quantity)
  case Event.Released(order, _)        => state.release(order)
  case Event.Sold(order, _)            => state.sell(order)
}
```

### State machine

A `StateMachine` is an aggregate that is always in one of a few named states. You declare, for each state, the commands that it accepts and the state that each one leads to. `Delivery` is one, and [its diagram](#the-diagram-of-a-state-machine) is drawn from the code. A state that can't be reached in the diagram, or a case that never applies because earlier ones always come first, is a compile error.

### Command, rejection and reply

A command asks one instance for a change. Its type says why it can be refused and what it replies when it is accepted:

```scala
type EditError     = NotYourOrder | CheckedOut
type CheckoutError = EditError | EmptyOrder

case CheckOut extends Command[CheckoutError, Receipt]
```

`ensure` refuses the command with a rejection unless its condition holds. A refused command changes nothing: it leaves the state as it was and emits no event. The commands of a state machine reply nothing, so they are a simple enum. A command that the current state doesn't accept is refused with `NotAllowed`, and the other rejections are in one `Error` type.

### Query

A query reads one instance and can't change it. It is a method of the aggregate, and it can be refused too:

```scala
def status(order: Id): Query[NotYourOrder, Status] = query(order) {
  mustBeCustomer
  state.status
}
```

### Event

An event says that something happened, such as `Order.Event.Placed`. A command emits it with `emit`, and the views and the policies of the model receive it. Each of them gets the events of one instance in the order in which they were emitted.

### Context

The context is what a command or a query knows about who sent it. Each aggregate names the type of the context it reads, such as `Customer` for `Order`, and reads it with `context`. The application passes one with each command and query, and a policy with each command: `shop.send(Order(order, CheckOut), ann)`. An aggregate that doesn't need one, such as `Inventory`, names `Unit` instead, and its commands and queries are sent without one: `shop.query(Inventory.stock(tea))`.

### Rule

A `Rule` is a check that several commands and queries share. It reads the state, the context, the id and the time, and refuses with its own rejections:

```scala
private def mustBeCustomer: Rule[NotYourOrder] =
  ensure(state.customer.forall(_ == context), NotYourOrder(id))
```

### Invariant

An invariant is something that must always be true, whatever commands are sent. `onState` states it about every state, `onCommand` about every accepted command, and `onEvent` about every event:

```scala
override val invariants = List(
  onState("the stock is never negative")(_.stock >= 0),
  onState("every reservation is positive")(_.reservations.values.forall(_ > 0)),
  onCommand("an item that is sold doesn't come back to the stock") { case Command.Sell(_) => after.stock == before.stock }
)
```

`onCommand` and `onEvent` can read the states `before` and `after` the command, and all the `events` that it emitted. `Fulfillment` refunds the customer for each event of a delivery, so `Delivery` states how many there are:

```scala
onCommand("a delivery that is cancelled, lost or returned is refunded once") { case Cancel(_) | ReportLost | Return => events.size == 1 }
```

The test runtime checks the invariants after each accepted command. The runtime of an application doesn't check them.

`Shop.check()` looks for a sequence of commands that breaks one. It sends sample commands from sample customers to one instance of each aggregate, and goes through every state that they reach, the ones that take the fewest commands first. If `Inventory` forgot to check the quantity of a reservation, the test would fail with the shortest way to break the rule:

```
Inventory Sku(a) breaks "every reservation is positive" after 1 command:
     State(0,Map())
  1. Reserve(OrderId(a),0) → State(0,Map(OrderId(a) -> 0))
```

When every rule holds, it prints how many states of each aggregate it reached:

```
Delivery OrderId(a): reached 30 states with the supplied samples. No new states after 5 commands.
```

The states of many aggregates have no end, or are too many to go through, so the exploration of each one stops after about two million states. `Shop.check(maxStates = 100_000)` changes this limit: fewer states when a check takes too long, or more to go further, which takes more time and memory. The test still passes when it stops at the limit, with a warning, since a rule may break further:

```
Inventory Sku(a): reached 100025 states with the supplied samples within 12 commands.
  Warning: it stopped at the limit of 100000 states, so it may have missed a broken rule. A higher maxStates or fewer samples go further.
```

`Shop.explore()` returns what `check` prints, one `Exploration` for each aggregate. Its `isComplete` is false when the limit or a failure stopped it, so a test can require that an aggregate is explored to the end:

```scala
assert(Delivery.explore().isComplete)
```

The samples of each type are derived from its definition. A `given Sample[Int] = Sample(0, 1, 100)` in the test replaces those of a type, for a rule that only breaks with other values.

### Deadline

A deadline is a command that an instance sends to itself later. Checking out an order schedules its cancellation:

```scala
schedule(30.minutes)(Command.Cancel("unpaid"))
```

A deadline can't be called off, so the command checks that it still applies. Here, `Cancel` is refused when the order is already paid.

A deadline can also be set for a time, such as the end of an auction:

```scala
schedule(closesAt)(Command.Close)
```

A deadline never runs before its time, but it can run a little later. A bid must then check that `now` is before `closesAt`, even if the auction isn't closed yet.

When a scheduled command throws, for example because of a bug, the runtime logs the error and tries the command again every 30 seconds, until it no longer throws. The other deadlines of the instance run meanwhile, so a deadline can run after one that was set for later. If a command must only run after another one, schedule it from that one.

### Time

`now` is the time at which a command or a query is handled, as a `java.time.Instant`. `Delivery` keeps the time at which it is received, and it can be returned for 14 days:

```scala
case Shipped(payment, _, tracking) => {
  case Receive => Received(payment, context, now)
  // ...
}
case Received(payment, _, at)      => {
  case Return =>
    ensure(now.isBefore(at + 14.days), TooLate)
    emit(Event.Returned(payment))
    Returned
}
```

`now` can be read wherever the context and the id can, and it is the same during a whole decision. A deadline counts from it too. A view reads the [time of an event](#view) instead. A policy has neither, so an event carries the time when a policy needs it.

The time comes from the clock of the node that handles the command. The clocks of several nodes can differ a little, so don't rely on `now` to order what different nodes do.

In a test, the time starts at 1970-01-01T00:00:00Z. Only `advance` moves it, and `shop.now` returns it:

```scala
shop.send(Delivery(order, Receive), ann)
assertEquals(shop.query(Delivery.status(order), ann), Right(Received("pay-42", ann, shop.now)))
shop.advance(14.days)
assertEquals(shop.send(Delivery(order, Return), ann), Left(TooLate))
```

`Shop.check()` gives every command the same time, so test the rules that depend on time passing with `advance`.

### View

A view is a read model: it folds events into a value for each key, for the questions that a single instance can't answer. `Sales` counts how many of each item are reserved and sold:

```scala
val on = from(Inventory) {
  case (sku, Inventory.Event.Reserved(_, quantity)) => at(sku)(_.reserve(quantity))
  case (sku, Inventory.Event.Released(_, quantity)) => at(sku)(_.release(quantity))
  case (sku, Inventory.Event.Sold(_, quantity))     => at(sku)(_.sell(quantity))
}
```

A runtime updates the views in the background, so a view can be a moment late.

A case can read `time`, which is the `now` of the command that emitted the event. This view counts what is sold each month:

```scala
object MonthlySales extends View[(Sku, YearMonth), Int] {
  def initial = 0

  val on = from(Inventory) {
    case (sku, Inventory.Event.Sold(_, quantity)) => at((sku, monthOf(time)))(_ + quantity)
  }

  private def monthOf(time: Instant): YearMonth = YearMonth.from(time.atZone(ZoneOffset.UTC))
}
```

When you add a view to a model, the runtime fills it from the history of the event-sourced aggregates that it reads. When you change what a view computes, raise its version, and the runtime computes it again from the history:

```scala
override val version = 2
```

Until the view is filled, `read` throws `RebuildInProgress`. The commands, the queries and the other views work meanwhile. Before you deploy such a change, know that:

- Only event-sourced aggregates have a history. A view gets the events of the others only from the deploy on, so a view that reads one of them can't have a version above 1, and creating the runtime fails if it has.
- Versions only go up, because a node only updates the version that it runs. Raise the version again to go back to the old code, or to deploy a version that nodes have run without.
- Stop the old nodes within an hour. The new version can miss what they write until the runtime reads the history again, an hour after it started to fill the view. After that, it no longer looks for what they write.
- The events of different instances have no order between them, also when a view is filled from the history.

### Policy

A policy says what the business does when something happens. It reacts to events by sending commands and by calling the outside world. `Fulfillment` follows an order once it is placed: it reserves the items, charges the customer, then pays the order, or cancels it.

```scala
case (order, Order.Event.Placed(customer, items, total)) =>
  val missing = items.find((sku, quantity) => send(Inventory(sku, Reserve(order, quantity))).isLeft)
  missing match {
    case Some((sku, _)) => send(Order(order, Cancel(s"${sku.value} is out of stock")), customer)
    case None           =>
      Payments.charge(order, customer, total) match {
        case Payment.Charged(id)      =>
          // The order can be cancelled before the bank answers.
          if (send(Order(order, Pay(id)), customer).isLeft) Payments.refund(id)
        case Payment.Declined(reason) => send(Order(order, Cancel(reason)), customer)
      }
  }
```

When the handling of an event fails, the runtime runs it again from the start. It doesn't apply twice the commands that an earlier run sent: each `send` gets its first outcome back. For this, the handling of an event must make the same calls and send the same commands in the same order each time.

By default, a policy tries an event 10 times in about 9 minutes, and it can override `retries`. After that, or at once when a run sends another command than an earlier run did in the same place, the policy gives up on the event, which goes to its `onFailure`. What `on` did isn't undone.

A policy or a view can read the events of several aggregates, combined with `orElse`. `Fulfillment` also refunds the customer when a delivery is cancelled, lost or returned:

```scala
val on = from(Order) {
  // The cases of an order.
} orElse from(Delivery) {
  case (_, Delivery.Event.Cancelled(payment)) => Payments.refund(payment)
  case (_, Delivery.Event.Lost(payment))      => Payments.refund(payment)
  case (_, Delivery.Event.Returned(payment))  => Payments.refund(payment)
}
```

### Capability and CallKey

A capability is an outside service that a policy needs. It is a plain trait, with a companion object that lets policies call it by its name:

```scala
trait Payments {
  def charge(order: OrderId, customer: Customer, amount: Money)(using CallKey): Payment
  def refund(payment: String)(using CallKey): Unit
}

object Payments extends Capability[Payments]
```

The application gives the implementation to the runtime, and a test gives a fake. An outcome that the business cares about, such as a declined card, is a value that the method returns. An exception is a technical failure, and makes the runtime try again.

Because a handling can run more than once, each call has a `CallKey`, which is the same each time the handling runs. The implementation passes it to its provider as an idempotency key, so that the customer is charged once.

Some providers accept no idempotency key. For them, `Retries.none` makes a single attempt, even after a crash, and `onFailure` says what to do when its outcome is unknown:

```scala
object CardCharge extends Policy[Payments] {
  override val retries = Retries.none

  val on = from(Authorization) {
    case (order, Begun(cents)) => send(Authorization(order, Settle(Payments.charge(order, cents))))
  }

  override val onFailure = from(Authorization) {
    case (order, Begun(_)) => send(Authorization(order, Settle(Charge.Unknown)))
  }
}
```

The card may have been charged all the same, so `Authorization` must replace `Unknown` with the outcome once it is known, and never the other way around.

### Dead letter

An event that `onFailure` doesn't match, or keeps failing on, becomes a dead letter: it is set aside with its error, and the policy goes on with the next events. Once the cause is fixed, an operator can replay it or drop it:

```scala
shop.deadLetters.foreach(letter => shop.replay(letter))
```

In the shop, when the bank is down for too long, the charge becomes a dead letter and the order is cancelled after 30 minutes. If the charge is then replayed, the customer is charged, the cancelled order refuses the payment, and `Fulfillment` refunds it.

A replay starts again from `on`, so it repeats the call of a policy with `Retries.none`.

### Runtime

A runtime runs a model on a store. It is in direct style: `send`, `query` and `read` block until they have the answer, so call them from virtual threads.

```scala
Using.resource(Runtime(Shop, store, BankPayments(bank))) { shop =>
  Abort {
    shop.send(Order(order, Order.Command.CheckOut), ann, id = "checkout-42")
    shop.query(Order.status(order), ann)
  }
}
```

A rejection ends the `Abort` block, which returns an `Either` with all the rejections that its calls can have. A command that is sent again to the same instance with the same `id` and the same context isn't applied again, and has the same outcome, so a client can safely retry a request. Another command with this `id`, or the same one with another context, is rejected with `IdReuse`. The compiler makes the application handle it, as it does for any other rejection.

Several runtimes, on one node or on many, can share a store. Each does a part of the background work: views, policies and deadlines. When one stops, the others take over its work.

### ZIO

`crucible-zio` has a runtime whose methods return ZIO effects. They fail with the rejections, or with a `RuntimeFailure` when the store fails. Its layer closes the runtime with its scope:

```scala
val shop = ZioRuntime.layer(Shop, store, BankPayments(bank))

ZIO.serviceWithZIO[ZioRuntime[Shop]](_.send(Order(order, Order.Command.CheckOut), ann))
```

A capability runs its `Task`s with `await`:

```scala
def refund(payment: String)(using call: CallKey): Unit = bank.refund(payment, call.key).await
```

### Ox

The runtime is in direct style, so it works with [Ox](https://ox.softwaremill.com) without another module. The scope of the application closes it:

```scala
val shop = useCloseableInScope(Runtime(Shop, store, BankPayments(bank)))
```

Policies run on the threads of the runtime, so a capability can't start a fork in the scope of the application. It opens its own scope with `supervised`, and closing the runtime interrupts the forks in it.

### Store

A store is where runtimes keep their data. `Store.inMemory()` is for tests and for trying a model. `PostgresStore(dataSource)` keeps it in Postgres, and creates its own tables. To follow the naming convention of your database, choose their names with `PostgresStore(dataSource, keys = "tbl_key", entries = "tbl_stream_entry")`. The application opens the pool of connections, and closes it after the runtime.

The values are kept as JSON. Their codecs are derived where the runtime is created, so your domain has no code for it.

### Test runtime

`TestRuntime` runs a model in memory, for tests. Each `send` returns once the views and the policies have handled what it led to. The time only moves when the test says so, and what is due later, such as a retry or a deadline, waits for it:

```scala
val payments = FakePayments()
val shop     = TestRuntime(Shop, payments)
payments.isDown = true
shop.send(Inventory(tea, Inventory.Command.Restock(20)), ann)
shop.send(Order(order, AddItem(tea, 3, Money(450))), ann)
shop.send(Order(order, CheckOut), ann)
shop.advance(30.minutes)
assertEquals(shop.query(Order.status(order), ann), Right(Order.Status.Cancelled("unpaid")))
```

The [stories of the shop](examples/domain/src/test/scala/shop/ShopStories.scala) are all written this way.

## The three outcomes of a state machine

A case of a state machine can accept a command, refuse it or leave it to the next case. Here is a support ticket, to which Bob sends `Assign("")`, a command without a name:

```scala
object Ticket extends StateMachine[TicketId, Person] {
  enum State {
    case Open
    case Assigned(name: String)
  }

  enum Error {
    case MissingName
  }

  enum Command {
    case Assign(name: String)
  }

  import Command.*, Error.*, State.*

  val machine = states(Open) {
    // One of the declarations below.
  }
}
```

**Falling through.** The guard of the first case doesn't match, so the next case that does decides. `Assign("")` assigns the ticket to whoever sends it:

```scala
case Open => { case Assign(name) if name.nonEmpty => Assigned(name) }
case Open => { case Assign(_) => Assigned(context.name) }
```

```scala
support.send(Ticket(ticket, Assign("")), bob) // Right(()), and the ticket is Assigned("bob")
```

**Refusing.** The case matches, and its transition refuses the command with `ensure`. No other case is tried:

```scala
case Open => {
  case Assign(name) =>
    ensure(name.nonEmpty, MissingName)
    Assigned(name)
}
```

```scala
support.send(Ticket(ticket, Assign("")), bob) // Left(MissingName), and the ticket is still Open
```

**Not allowed.** No case matches. You declare nothing for this: the command is refused with `NotAllowed`, which says what the state was and what the command was.

```scala
case Open => { case Assign(name) if name.nonEmpty => Assigned(name) }
```

```scala
support.send(Ticket(ticket, Assign("")), bob) // Left(NotAllowed(Open, Assign(""))), and the ticket is still Open
```

Use a guard when another case should decide, and `ensure` when the caller should know what is wrong.

## Long commands

When the code of a command gets long, move it to its own method and write its rejections and its reply in the result type, as `Order` does:

```scala
def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
  // ...
  case Command.CheckOut => checkOut()
}

private def checkOut(): Decide[CheckoutError, Receipt] = {
  mustBeOpenToCustomer
  ensure(state.items.nonEmpty, EmptyOrder(id))
  update(_.checkOut)
  emit(Event.Placed(context, state.quantities, state.total))
  schedule(30.minutes)(Command.Cancel("unpaid"))
  Receipt(id, context, state.items, state.total)
}
```

`handle` is easier to read, and so are the compile errors. Suppose that the code ends with `state.items` instead of the receipt. Inside `handle`, the compiler only knows the reply as `A`:

```
85 |      state.items
   |      ^^^^^^^^^^^
   |Found:    (shop.Order.State#items : Map[shop.Sku, shop.Order.Line])
   |Required: A
   |
   |where:    A is a type in method handle with bounds >: shop.Order.Receipt
```

In the method, it names the type that you need:

```
114 |    state.items
    |    ^^^^^^^^^^^
    |   Found:    (shop.Order.State#items : Map[shop.Sku, shop.Order.Line])
    |   Required: shop.Order.Receipt
```

## The diagram of a state machine

`Delivery.mermaid` is the state machine as a [Mermaid](https://mermaid.js.org) diagram, which GitHub and many other tools draw. A rejection is shown after a cross:

```mermaid
stateDiagram-v2
  direction LR
  [*] --> Waiting
  Waiting --> Ready : Prepare
  Ready --> Packed : Pack / ✗ NoParcels
  Ready --> Cancelled : Cancel
  Packed --> Shipped : Ship
  Packed --> Cancelled : Cancel
  Shipped --> Received : Receive
  Shipped --> Lost : ReportLost
  Received --> Returned : Return / ✗ TooLate
  Returned --> [*]
  Cancelled --> [*]
  Lost --> [*]
```

A test checks that this diagram is the one of the code.

When a transition calls a rule, the diagram shows every case in the rule's type. If the rule is an `inline def`, the diagram only shows the rejections in its body, so the type can be the whole `Error` enum:

```scala
private inline def mustHaveParcels(parcels: Int): Rule[Error] =
  ensure(parcels > 0, NoParcels)
```

The diagram shows every rejection that the code of a transition declares, even one that can't happen because an earlier command already checked for it. When a state needs a value that an earlier command checked, keep the value in the state. `Delivery` keeps the payment from `Ready` on, so `Cancel` can refund it without checking that there is one:

```scala
case Ready(payment) => {
  case Cancel(reason) =>
    emit(Event.Cancelled(payment))
    Cancelled(reason)
  // ...
}
```

## Run the shop

[`examples/app`](examples/app) is a small HTTP server that runs the shop on Postgres, with [Tapir](https://tapir.softwaremill.com). It is written twice: in [direct style with Ox](examples/app/direct/src/main/scala/shop/app) and with [ZIO](examples/app/zio/src/main/scala/shop/app). You need a JDK, sbt, Docker and curl.

Start Postgres, then the server, from the root of this repository:

```console
$ docker compose up --detach --wait
$ sbt examplesDirect/run
```

For the ZIO server, run `sbt examplesZio/run` instead.

The server is ready when it prints `The shop is open on http://localhost:8080`. It connects to the database that [`compose.yaml`](compose.yaml) starts. The environment variables `DATABASE_URL`, `DATABASE_USER`, `DATABASE_PASSWORD` and `PORT` replace its settings.

In another terminal, the warehouse receives teas and mugs. The prices come from the catalog of the server:

```console
$ curl -X POST localhost:8080/items/tea/restock -H 'Customer: warehouse' -d '{"quantity":20}'
{"sku":"tea","price":4.50,"stock":20}
$ curl -X POST localhost:8080/items/mug/restock -H 'Customer: warehouse' -d '{"quantity":5}'
{"sku":"mug","price":12.00,"stock":5}
```

The `Customer` header says who sends the request. It is the context of the commands, and a real shop would find it from a session or a token.

Ann adds two teas and a mug to order 42, and Bob can't read it:

```console
$ curl -X POST localhost:8080/orders/42/items -H 'Customer: ann' -d '{"sku":"tea","quantity":2}'
{"sku":"tea","quantity":2,"price":4.50}
$ curl -X POST localhost:8080/orders/42/items -H 'Customer: ann' -d '{"sku":"mug","quantity":1}'
{"sku":"mug","quantity":1,"price":12.00}
$ curl localhost:8080/orders/42 -H 'Customer: bob'
{"error":"Order 42 belongs to another customer."}
```

She checks out. The `Idempotency-Key` is the id of the command, so she gets the same receipt when she sends the request again:

```console
$ curl -X POST localhost:8080/orders/42/checkout -H 'Customer: ann' -H 'Idempotency-Key: checkout-42'
{"order":"42","customer":"ann","items":[{"sku":"tea","quantity":2,"price":4.50},{"sku":"mug","quantity":1,"price":12.00}],"total":21.00}
$ curl -X POST localhost:8080/orders/42/checkout -H 'Customer: ann' -H 'Idempotency-Key: checkout-42'
{"order":"42","customer":"ann","items":[{"sku":"tea","quantity":2,"price":4.50},{"sku":"mug","quantity":1,"price":12.00}],"total":21.00}
```

In the background, `Fulfillment` reserves the items, charges Ann and pays the order. The bank is a fake that runs in the server and accepts every charge. The terminal of the server shows `The bank charges ann 2100 cents for 42.`, and a moment later the order is paid and the teas are sold:

```console
$ curl localhost:8080/orders/42 -H 'Customer: ann'
{"order":"42","status":"paid","payment":"pay-42","items":[{"sku":"tea","quantity":2,"price":4.50},{"sku":"mug","quantity":1,"price":12.00}],"total":21.00,"delivery":"ready"}
$ curl localhost:8080/items/tea/sales -H 'Customer: ann'
{"reserved":0,"sold":2}
$ curl localhost:8080/items/tea -H 'Customer: ann'
{"sku":"tea","price":4.50,"stock":18}
```

The warehouse packs the order. It can't be received before it is shipped. The calls that change the delivery reply nothing when they are accepted:

```console
$ curl -X PATCH localhost:8080/orders/42/delivery -H 'Customer: warehouse' -d '{"status":"packed","parcels":1}'
$ curl -X PATCH localhost:8080/orders/42/delivery -H 'Customer: ann' -d '{"status":"received"}'
{"error":"The delivery is packed, so this change isn't possible."}
$ curl -X PATCH localhost:8080/orders/42/delivery -H 'Customer: warehouse' -d '{"status":"shipped","tracking":"XY123"}'
$ curl -X PATCH localhost:8080/orders/42/delivery -H 'Customer: ann' -d '{"status":"received"}'
$ curl localhost:8080/orders/42 -H 'Customer: ann'
{"order":"42","status":"paid","payment":"pay-42","items":[{"sku":"tea","quantity":2,"price":4.50},{"sku":"mug","quantity":1,"price":12.00}],"total":21.00,"delivery":"received"}
```

Ann changes her mind and returns the order within 14 days. A moment later, the terminal of the server shows `The bank refunds pay-42.` The shop doesn't put the returned items back in stock:

```console
$ curl -X PATCH localhost:8080/orders/42/delivery -H 'Customer: ann' -d '{"status":"returned"}'
$ curl localhost:8080/orders/42 -H 'Customer: ann'
{"order":"42","status":"paid","payment":"pay-42","items":[{"sku":"tea","quantity":2,"price":4.50},{"sku":"mug","quantity":1,"price":12.00}],"total":21.00,"delivery":"returned"}
$ curl localhost:8080/items/mug -H 'Customer: ann'
{"sku":"mug","price":12.00,"stock":4}
```

Bob orders six mugs, but only four are left. A moment after he checks out, his order is cancelled, and he isn't charged:

```console
$ curl -X POST localhost:8080/orders/43/items -H 'Customer: bob' -d '{"sku":"mug","quantity":6}'
{"sku":"mug","quantity":6,"price":12.00}
$ curl -X POST localhost:8080/orders/43/checkout -H 'Customer: bob' -H 'Idempotency-Key: checkout-43'
{"order":"43","customer":"bob","items":[{"sku":"mug","quantity":6,"price":12.00}],"total":72.00}
$ curl localhost:8080/orders/43 -H 'Customer: bob'
{"order":"43","status":"cancelled","reason":"mug is out of stock","items":[{"sku":"mug","quantity":6,"price":12.00}],"total":72.00}
```

Press Ctrl+C to stop the server. It closes its runtime and its connections, and sbt then prints an error with the exit code 130, because the process was interrupted. The orders are in Postgres, so they are still there when you start it again. To remove the database with everything in it:

```console
$ docker compose down --volumes
```
