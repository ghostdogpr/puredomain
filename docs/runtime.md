# Runtime

A runtime connects a [model](./project-setup.md#where-to-declare-the-model) to a store. It handles commands and queries from the application and runs views, policies and scheduled commands in the background.

Open a runtime when the application starts and share it across requests. Several runtimes can share a store, even on different servers.

## Opening and closing a runtime

Pass the store and the [capabilities](./policies.md#running-a-policy) your policies need to `Runtime`. The shop needs an implementation of `Payments`. Here `serve` handles requests until the server shuts down.

```scala ignore
import scala.util.Using
import crucible.runtime.*
import shop.*

def runShop(store: Store, payments: Payments)(
  serve: Runtime[Shop] => Unit
): Unit =
  Using.resource(Runtime(Shop, store, payments))(serve)
```

Use `Store.inMemory()` to try the application locally. Each call creates a fresh store. To keep orders across restarts, [use Postgres](#using-postgres) or implement the [store interface](https://github.com/ghostdogpr/crucible/blob/main/runtime/src/main/scala/crucible/runtime/Store.scala) for another database.

`Using.resource` closes the runtime when `serve` returns or throws. Let the server finish its requests before leaving the block. Closing interrupts the background threads and waits for them to finish. Make sure calls to external services respond to interruption. Another runtime sharing the store can pick up unfinished work, including one that starts later.

## Sending a command

The direct runtime blocks the calling thread while it waits for the store. Call it from a virtual thread. In the examples below, `shop` is a `Runtime[Shop]`.

```scala ignore
val order = OrderId("42")
val ann = Customer("ann")

val result: Either[Order.CheckoutError | IdReuse, Order.Receipt] =
  Abort {
    shop.send(Order(order, Order.Command.CheckOut), ann, id = "req-7")
  }
```

Inside `Abort`, `send` returns the reply directly. A rejection ends the block with `Left(reason)`. If every call succeeds, the block returns `Right` with its last value. Scala checks that the error type covers every possible rejection, including `IdReuse` when you supply a command id.

Each command commits independently. If a second command in the block fails, the first one still stands. A successful checkout gives Ann a receipt as soon as the order and the work it triggered are saved. The [payment policy](./policies.md) may still be waiting for the bank.

## Retrying a request

The order id (`"42"`) identifies the order. The command id (`"req-7"`) identifies one attempt by the customer to check out. Generate it once per request and keep it across network retries. The [shop server](https://github.com/ghostdogpr/crucible/blob/main/examples/app/src/main/scala/shop/app/Endpoints.scala) takes it from the `Idempotency-Key` header.

Suppose Ann tried to check out an empty order, then added tea. What happens if the client sends checkout again?

| Request on order 42 | Result |
| --- | --- |
| Ann retries `CheckOut` with `req-7` | She gets the original `EmptyOrder` rejection, even though the order now contains tea. |
| Ann sends `CheckOut` with a fresh id | The shop decides the command against the current order. |
| Bob uses `req-7`, or Ann uses it for a different command | The runtime rejects the request with `IdReuse`. |

The runtime stores the outcome of each identified command on that instance. These records don't expire. Order 43 can use `req-7` independently of order 42. Without a command id, every call is a new request.

On a retry, Crucible compares the command and context with the saved values using Scala's `==`. Use types with value equality. Two arrays with the same elements can compare unequal and cause `IdReuse`. When both values match, the runtime returns the original reply or rejection without applying the command again.

## Concurrent commands

Crucible uses **optimistic concurrency**. The runtime reads an instance's state and version, decides the command, then asks the store to save the result only if the version still matches.

Suppose Ann and Bob both try to reserve the last box of tea. Two servers read version 7 of the same `Inventory` instance. Both see one box available.

1. Ann's reservation reaches the store first. The store saves it and advances the version to 8.
2. Bob's server tries to write against version 7. The store detects the version conflict and saves none of Bob's changes.
3. Bob's server decides the command again against version 8. This time `Inventory` rejects the reservation with `OutOfStock`.

The callers see the same results as if the commands had run one after the other. Under heavy contention, one command may need several attempts.

This is where [safe mode](./getting-started.md#no-side-effects) pays off. The compiler ensures that deciding a command has no external side effects, so Crucible can run the decision again as many times as necessary. Only the successful write makes the changes visible.

::: tip Reducing contention on a busy instance
If many commands target the same instance, you can reduce contention by processing them one at a time. Different instances can still proceed in parallel.

For example, you could send commands through [Kafka](https://kafka.apache.org/41/getting-started/introduction/) using the aggregate instance id as the message key, and process each partition sequentially. Another option is [Shard](https://ghostdogpr.github.io/shard/entities), with one entity per instance.

Commands sent directly by policies can still conflict with those requests. Crucible checks the version either way.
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

## Handling failures

The direct runtime throws a `RuntimeFailure` when it can't complete an operation. These exceptions reach the caller even inside `Abort`.

| Failure | What to do |
| --- | --- |
| `StoreFailure` | The store couldn't confirm the operation. Only retry a command automatically if you sent it with an id. |
| `CodecFailure` | Check the value and its [JSON format](./deploying-changes.md#testing-stored-values). The runtime couldn't write or read it. |
| `RebuildInProgress` | [The view is being built](./events-and-views.md#while-the-view-is-being-built). Retry the read later. |

::: warning Retrying after a store failure
The store may have saved the command before the connection failed. If you supplied an id, retry with the same command, context and id. Without an id, retrying `AddItem` can add the same boxes twice.
:::

Exceptions thrown by your command or query reach the caller unchanged. For failures in background work, check the JDK `System.Logger` named `crucible.runtime` and the model's [dead letters](./policies.md#dead-letters).

## Using Postgres

After adding the [Postgres dependencies](./project-setup.md#choosing-the-application-dependencies), pass a JDBC `DataSource` to `PostgresStore`. It creates missing tables on startup. If the tables already exist, the application can use a database role without permission to create them. The application owns the pool, so close it after the runtime.

```scala ignore
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import crucible.postgres.PostgresStore

def runPostgres(config: HikariConfig, payments: Payments)(
  serve: Runtime[Shop] => Unit
): Unit =
  Using.resource(new HikariDataSource(config)) { pool =>
    runShop(PostgresStore(pool), payments)(serve)
  }
```

The [shop's settings](https://github.com/ghostdogpr/crucible/blob/main/examples/app/src/main/scala/shop/app/Settings.scala) show how to configure the pool from environment variables.

### Choosing table names

By default, `PostgresStore` uses `crucible_keys` and `crucible_stream_entries`. To follow your database's naming convention, supply the names when you open the store.

```scala ignore
PostgresStore(pool, keys = "tbl_key", entries = "tbl_stream_entry")
```

The store preserves case. Set the schema on the JDBC connection. Passing `keys = "shop.tbl_key"` creates a table named `shop.tbl_key` in the current schema, including the dot. The index on the keys table takes its name from that table with `_wake` appended, so this example creates `tbl_key_wake`.

::: warning Renaming an existing store
Changing these arguments doesn't move any data. The store creates empty tables for names it can't find. To keep your data, stop every server, rename the tables and the index in Postgres, then restart all servers with the new names.
:::

## Ox

With Ox, register the runtime with `useCloseableInScope` in the application's `Ox` scope. The [direct shop server](https://github.com/ghostdogpr/crucible/blob/main/examples/app/direct/src/main/scala/shop/app/ShopApp.scala) acquires the pool, runtime and server in that order so they close in reverse order.

Policies run on the runtime's own threads. If a capability needs to fork work, open a scope with `supervised` inside the capability.

## ZIO

Opening a Postgres store checks the tables synchronously. Use `ZIO.attemptBlocking(PostgresStore(pool))` when you create the store.

`ZioRuntime` runs store calls on ZIO's blocking threads. Its layer closes the runtime when the scope ends. With `store` and `payments` in scope, you can send the same checkout request as a ZIO effect.

```scala ignore
import zio.ZIO

val layer = ZioRuntime.layer(Shop, store, payments)
val checkout = ZIO.serviceWithZIO[ZioRuntime[Shop]] { shop =>
  shop.send(Order(order, Order.Command.CheckOut), ann, id = "req-7")
}
```

The effect's error channel includes `Order.CheckoutError`, `IdReuse` and `RuntimeFailure`. The [ZIO shop server](https://github.com/ghostdogpr/crucible/blob/main/examples/app/zio/src/main/scala/shop/app/ShopApp.scala) provides the layer for the lifetime of the server.

Inside a capability called by a ZIO policy, import `crucible.runtime.await` and use `.await` to run a `Task`. The [shop's payment adapter](https://github.com/ghostdogpr/crucible/blob/main/examples/app/zio/src/main/scala/shop/app/Bank.scala) uses it to wait for the bank's answer.
