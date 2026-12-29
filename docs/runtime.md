# Runtime

A runtime connects a [model](./project-setup.md#where-to-declare-the-model) to a store. It handles commands and queries from the application and runs views, policies and scheduled commands in the background.

Open a runtime when the application starts and share it across requests. Several runtimes can share a store, even on different servers.

A slow external service delays only the [policy that calls it](./policies.md#retries). The views, the scheduled commands and the other policies go on.

## Opening and closing a runtime

Pass the store and the [capabilities](./policies.md#running-a-policy) your policies need to `Runtime`. The shop needs an implementation of `Payments`. Here `serve` handles requests until the server shuts down.

```scala ignore
import scala.util.Using
import puredomain.runtime.*
import shop.*

def runShop(store: Store, payments: Payments)(
  serve: Runtime[Shop] => Unit
): Unit =
  Using.resource(Runtime(Shop, store, payments))(serve)
```

Use `Store.inMemory()` to try the application locally. Each call creates a fresh store. To keep orders across restarts, [use Postgres](#using-postgres) or implement the [store interface](https://github.com/ghostdogpr/puredomain/blob/main/runtime/src/main/scala/puredomain/runtime/Store.scala) for another database.

The runtime stores values as JSON. PureDomain derives the codecs with jsoniter-scala where you create the runtime. To choose how a type `A` is stored, bring a `given JsonValueCodec[A]` into scope there.

`Using.resource` closes the runtime when `serve` returns or throws. Let the server finish its requests before leaving the block. Closing interrupts the background threads and waits for them to finish. Make sure calls to external services respond to interruption. Another runtime sharing the store can pick up unfinished work immediately after a normal shutdown or within about 10 seconds after a crash.

## Sending a command

The direct runtime blocks the calling thread while it waits for the store. Call it from a virtual thread. In the examples below, `shop` is a `Runtime[Shop]`.

```scala ignore
val order = OrderId("42")
val ann = Customer("ann")

val result: Either[Order.CheckoutError, Order.Receipt] =
  Abort {
    shop.send(Order(order, Order.Command.CheckOut), ann, id = "req-7")
  }
```

Inside `Abort`, `send` returns the reply directly. A rejection ends the block with `Left(reason)`. If every call succeeds, the block returns `Right` with its last value. Scala checks that the error type covers every possible rejection.

Each command commits independently. If a second command in the block fails, the first one still stands. A successful checkout gives Ann a receipt as soon as the order and the work it triggered are saved. The [payment policy](./policies.md) may still be waiting for the bank.

### Sending a transaction

Prefer one command when a single instance can decide. Use a **transaction** when several instances must change together. To add transfers to the [bank example](./getting-started.md#the-complete-example), replace `val Bank = Model(Account)` in `Account.scala` with the following.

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

Pass the fields of `Command` to `Transfer`. If Alice has 10, `Abort { bank.send(Transfer(alice, AccountId("bob"), 4), id = "req-7") }` returns `Right(6)`, her remaining balance. While the store keeps the outcome, you can [retry](#retrying-a-request) with the same id without paying Bob twice.

Only the account's own commands can change it. You can read the updated balance with `payer.state.balance` and check an [aggregate rule](./aggregates.md#reusable-rules) with `payer.ensure(rule)`. Pass the [context](./aggregates.md#identity-and-context) to `handle` or `ensure` as a second argument if needed.

The compiler checks that the transaction's header names every aggregate it uses and that `Error` covers every rejection, including `NotAllowed` for a state machine.

If either account rejects its command, the transfer returns that rejection and neither balance changes. PureDomain saves all changes together, including events and scheduled commands. Even transfers in opposite directions can't deadlock.

`Bank.check()` skips transactions. To test a transfer, use [`TestRuntime.send`](./testing.md#sending-commands), which checks the account's invariants after each accepted command.

## Retrying a request

The order id (`"42"`) identifies the order. The command id (`"req-7"`) identifies one attempt by the customer to check out. Generate it once per request and keep it across network retries. The [shop server](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/app/src/main/scala/shop/app/Endpoints.scala) takes it from the `Idempotency-Key` header.

Suppose Ann tried to check out an empty order, then added tea. What happens if the client sends checkout again?

| Request on order 42 | Result |
| --- | --- |
| Ann retries `CheckOut` with `req-7` | She gets the original `EmptyOrder` rejection, even though the order now contains tea. |
| Ann sends `CheckOut` with a fresh id | The shop decides the command against the current order. |
| Bob uses `req-7`, or Ann uses it for a different command | The runtime throws `IdReuse` and doesn't apply the command. |

The runtime stores the outcome of each identified command on that instance. Order 43 can use `req-7` independently of order 42. Without a command id, every call is a new request.

On a retry, PureDomain compares the command and context with the saved ones. Each matches if it's equal with Scala's `==` or has the same JSON. When both match, the runtime returns the original reply or rejection without applying the command again.

By default, outcomes expire 7 days after the first send. Every runtime removes expired outcomes from its store about once a minute. They never expire in `TestRuntime`. [Deleting an instance](#deleting-an-instance) removes its command outcomes even if they haven't expired.

Once the runtime removes the outcome, PureDomain treats the id as new and decides the command against the current state. The same command can take effect twice, and a different command or context no longer causes `IdReuse`.

With `import scala.concurrent.duration.*`, use `Runtime(Shop, store, Settings(keepOutcomes = 30.days), payments)` for 30 days. `ZioRuntime.layer` takes the same settings. Each outcome keeps the limit set when it was saved. With `keepOutcomes = Duration.Inf`, the outcomes that this runtime saves never expire.

`keepOutcomes` doesn't apply to commands a policy sends. The runtime keeps their outcomes while the policy retries the event and while you can replay it as a [dead letter](./policies.md#dead-letters). It removes them when the policy finishes handling the event, you drop the dead letter or you delete the instance that emitted the event.

## Concurrent commands

Commands to the same instance give the same results as if they ran one after the other. If Ann and Bob both try to reserve the last box of tea, only one succeeds. Inside a runtime, the commands of an instance take turns. Between runtimes, PureDomain uses **optimistic concurrency**: when another runtime changes the instance before this one can save a decision, it decides the command again against the new state. Under heavy contention this can happen several times. It's safe to retry because [safe mode](./getting-started.md#no-side-effects) rules out external side effects during the decision.

::: tip Reducing contention on a busy instance
If many commands target the same instance from several servers, you can reduce contention by processing them all on one server. Different instances can still proceed in parallel.

For example, you could send commands through [Kafka](https://kafka.apache.org/41/getting-started/introduction/) using the aggregate instance id as the message key, and process each partition sequentially. Another option is [Shard](https://ghostdogpr.github.io/shard/entities), with one entity per instance.

Commands sent directly by policies can still conflict with those requests. PureDomain checks the version either way.
:::

If each warehouse can decide reservations independently, you can also track stock per product and warehouse. Requests for the same product in different warehouses then update separate instances.

## Reading the result

Use a [query](./aggregates.md#queries) to ask the order for its current status. To see how many boxes the shop has sold across all orders, [read the view](./events-and-views.md#reading-a-view).

```scala ignore
val status = Abort { shop.query(Order.status(order), ann) }
val stock = shop.query(Inventory.stock(Sku("tea")))
val sales = shop.read(Sales(Sku("tea")))
```

`Order.status` rejects Ann's request if she asks about Bob's order. `Inventory.stock` needs no context and has `Nothing` as its rejection type, so it returns an `Int` without `Abort`. `read` also returns its value directly, though the view may still be processing recent sales.

## Deleting an instance

Suppose the shop adds a `Profile` aggregate for customers' contact details. To delete Ann's profile, call `shop.delete(Profile, ann)` from the application. Commands, policies and transactions can't delete instances.

`delete` removes the instance's stored state. For an `EventSourced` instance, it removes both the history and the [snapshot](./aggregates.md#snapshots). It also removes scheduled commands, [dead letters](./policies.md#dead-letters) and the outcomes of commands the application sent to the instance with an id. The next use of the instance starts from `initial`.

`Runtime` and [`TestRuntime`](./testing.md#testing-a-retry) return once deletion is complete. On [`ZioRuntime`](#zio), the effect succeeds at that point. If deletion fails, call `delete` again.

**The instance id stays in the store.** Keep personal data such as email addresses out of ids and [events](./events-and-views.md#what-belongs-in-an-event). Transaction outcomes stay until they expire. Other instances' dead letters can still contain events or commands about Ann.

Before deletion, views finish processing the instance, including any pending `fill` and its last events. They keep the resulting values. A view you [add or rebuild](./events-and-views.md#adding-or-changing-a-view) after deletion gets nothing from that instance.

To reset Ann's value in a view, have a `Close` command emit `Closed` and add this case to the view's `from(Profile)` block.

```scala ignore
case (customer, Profile.Event.Closed) => update(customer)(_ => initial)
```

The view still lists her id with `initial`.

The application can then delete the profile as soon as `Close` succeeds.

```scala ignore
shop.send(Profile(ann, Profile.Command.Close))
shop.delete(Profile, ann)
```

The runtime drops events that policies still have to handle. If a policy sends a confirmation email on `Closed`, deleting the profile right away can skip the email. A policy that's already running can still make its external call.

During a [rolling deployment](./deploying-changes.md#background-work-during-a-rollout), `delete` only handles work for the views and policies in the server's own version of the model.

## Handling failures

The direct runtime throws a `RuntimeFailure` when it can't complete an operation. These exceptions reach the caller even inside `Abort`.

| Failure | What to do |
| --- | --- |
| `StoreFailure` | The store couldn't confirm the operation. Only retry a command automatically if you sent it with an id. |
| `CodecFailure` | Check the value and its [JSON format](./deploying-changes.md#testing-stored-values). The runtime couldn't write or read it, or the store refused it. |
| `IdReuse` | The command id [was already used](#retrying-a-request) for another command or context. If your server takes the id from its clients, answer with HTTP status 422. |
| `RebuildInProgress` | [The view is being built](./events-and-views.md#while-the-view-is-being-built). Retry the read later. |

::: warning Retrying after a store failure
The store may have saved the command before the connection failed. If you supplied an id, retry with the same command, context and id [while the store keeps the outcome](#retrying-a-request). Without an id, retrying `AddItem` can add the same boxes twice.
:::

A `send` whose thread is interrupted while it waits for [its turn](#concurrent-commands) throws an `InterruptedException`, and the command isn't applied.

Exceptions thrown by your command or query reach the caller unchanged. For failures in background work, check the JDK `System.Logger` named `puredomain.runtime` and the model's [dead letters](./policies.md#dead-letters).

## Monitoring background work

`shop.lag(Fulfillment)` returns the age of the oldest event the policy hasn't finished handling. You can report this duration to your existing monitoring tool and set an alert, for example when the delay exceeds three minutes.

`shop.lag(Sales)` measures the same delay for the view. It doesn't track the [initial build](./events-and-views.md#while-the-view-is-being-built).

For an aggregate, `lag` measures how late its [scheduled commands](./time-and-deadlines.md#scheduling-a-command) are. If two cancellations are 10 and 40 seconds late, `shop.lag(Order)` returns 40 seconds.

Each call covers all servers that share the store and returns zero when nothing is late. Work still counts while it runs or waits for a retry. [Dead letters](./policies.md#dead-letters) don't count.

## Using Postgres

After adding the [Postgres dependencies](./project-setup.md#choosing-the-application-dependencies), pass a JDBC `DataSource` to `PostgresStore`. It creates its table on startup if it's missing. If the table already exists, the application can use a database role without permission to create them. The application owns the pool, so close it after the runtime.

```scala ignore
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import puredomain.postgres.PostgresStore

def runPostgres(config: HikariConfig, payments: Payments)(
  serve: Runtime[Shop] => Unit
): Unit =
  Using.resource(new HikariDataSource(config)) { pool =>
    runShop(PostgresStore(pool), payments)(serve)
  }
```

The [shop's settings](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/app/src/main/scala/shop/app/Settings.scala) show how to configure the pool from environment variables.

### Choosing the table name

By default, `PostgresStore` keeps everything in one table, `puredomain_rows`. To follow your database's naming convention, supply another name when you open the store.

```scala ignore
PostgresStore(pool, rows = "tbl_row")
```

Postgres names the two indexes after the table and their columns: `tbl_row_group_ready_idx` and `tbl_row_group_due_idx`.

The store preserves case. Set the schema on the JDBC connection. Passing `rows = "shop.tbl_row"` creates a table named `shop.tbl_row` in the current schema, including the dot.

::: warning Renaming an existing store
Changing this argument doesn't move any data. If the store can't find a table with the new name, it creates an empty one. To keep your data, stop every server, rename the table in Postgres, then restart all servers with the new name.
:::

### Using your own tables

`PostgresStore` keeps states and view values as JSON. If you want to list them in SQL or join them with other tables, you can keep an aggregate or a view in a table of your own instead. For example, the shop could keep its [`Sales` view](./events-and-views.md#defining-a-view) in this table.

```sql
CREATE TABLE sales (
  sku      text PRIMARY KEY,
  reserved int  NOT NULL,
  sold     int  NOT NULL
)
```

Extend `Table` to read and write a row with [Magnum](https://github.com/AugustNagro/magnum), which comes with `puredomain-postgres`. Then pass the table to the store.

```scala ignore
import com.augustnagro.magnum.{sql, DbCon, DbTx}
import puredomain.postgres.{PostgresStore, Table}

object SalesTable extends Table(Sales) {
  def read(sku: Sku)(using DbCon): Option[Sales.Item] =
    sql"SELECT reserved, sold FROM sales WHERE sku = ${sku.value}"
      .query[(Int, Int)]
      .run()
      .headOption
      .map(Sales.Item(_, _))

  def write(sku: Sku, item: Sales.Item)(using DbTx): Unit =
    sql"""INSERT INTO sales (sku, reserved, sold)
          VALUES (${sku.value}, ${item.reserved}, ${item.sold})
          ON CONFLICT (sku) DO UPDATE SET
            reserved = EXCLUDED.reserved,
            sold = EXCLUDED.sold""".update.run()
}

PostgresStore(pool, tables = List(SalesTable))
```

The table holds the only copy of the counts. Your application creates it and is the only owner of its schema. Any query can read the rows, but once PureDomain uses the table, only PureDomain should write them.

`read` must return exactly what `write` was given. For example, if you store the items of a `Map` as rows, their order is lost unless a column keeps it.

If you give the runtime a `JsonValueCodec` for the id or the value instead of the derived one, give the same codec to the table.

You can do the same for an `Aggregate` or a `StateMachine`. Its table also takes `ids`, a query for the ids of all the rows, which the runtime uses to [start from existing rows](#starting-from-existing-rows).

```scala ignore
object OrderTable extends Table(
      Order,
      ids = sql"SELECT id FROM orders ORDER BY id".query[String].run().map(OrderId(_))
    ) {
  // read and write, as above
}
```

You can't keep an `EventSourced` aggregate in your own table. Instead, define a view with the data you want to query and give it a table. When you [raise the version of a view](./events-and-views.md#adding-or-changing-a-view), give the new version another table.

When you [delete an instance](#deleting-an-instance), `Table.delete` writes `initial` to its row. Override it with a SQL `DELETE` if you need to remove the row.

::: warning Adding a table to an existing store
If PureDomain has already saved states or values as JSON, they stay as JSON until they next change, so joins miss them. It's best to add the table before PureDomain saves any data for this aggregate or view. Stop every server that runs without the table first, since it can't read what the table holds. For the same reason, you can't remove the table from the store later without losing access to its data.
:::

### Starting from existing rows

An `Aggregate` or a `StateMachine` starts from the rows that are already in its table, so you can use PureDomain with an `orders` table that your application already fills. Queries see these orders, and commands are decided on them. An order without a row starts at `initial`. If PureDomain has already saved an order as JSON, it uses that state, and overwrites the row when the state next changes.

- Before you start the runtime, stop the code that wrote to the table. If this code changes an order between the moment PureDomain reads it and its first write, its change is lost.
- Existing rows have no past events and no scheduled commands. For example, if an order in the [shop](./shop.md) was already placed, the payment policy doesn't run for it, and it isn't cancelled after 30 minutes.
- To [fill a view](./events-and-views.md#adding-or-changing-a-view) from an aggregate's table, the runtime reads the rows of the `ids` that you give to its table. Rows PureDomain has never written come first in `oldest`, in the order of `ids`.
- A new view that reads the aggregate needs a `fill` if its table has rows. Without one, the runtime doesn't start.
- The view's own table must be empty. The view ignores existing rows and overwrites them as it saves its values.

## Ox

With Ox, register the runtime with `useCloseableInScope` in the application's `Ox` scope. The [direct shop server](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/app/direct/src/main/scala/shop/app/ShopApp.scala) acquires the pool, runtime and server in that order so they close in reverse order.

Policies run on the runtime's own threads. If a capability needs to fork work, open a scope with `supervised` inside the capability.

## ZIO

Opening a Postgres store checks its table synchronously. Use `ZIO.attemptBlocking(PostgresStore(pool))` when you create the store.

`ZioRuntime` runs store calls on ZIO's blocking threads. Its layer closes the runtime when the scope ends. With `store` and `payments` in scope, you can send the same checkout request as a ZIO effect.

```scala ignore
import zio.ZIO

val layer = ZioRuntime.layer(Shop, store, payments)
val checkout = ZIO.serviceWithZIO[ZioRuntime[Shop]] { shop =>
  shop.send(Order(order, Order.Command.CheckOut), ann, id = "req-7")
}
```

The effect's error channel includes `Order.CheckoutError` and `RuntimeFailure`. The [ZIO shop server](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/app/zio/src/main/scala/shop/app/ShopApp.scala) provides the layer for the lifetime of the server.

Inside a capability called by a ZIO policy, import `puredomain.runtime.await` and use `.await` to run a `Task`. The [shop's payment adapter](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/app/zio/src/main/scala/shop/app/Bank.scala) uses it to wait for the bank's answer.
