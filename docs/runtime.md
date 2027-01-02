# Runtime

A runtime connects a [model](./project-setup.md#where-to-declare-the-model) to a store. It handles commands and queries from the application and runs views, policies and scheduled commands in the background.

Open a runtime when the application starts and share it across requests. Several runtimes can share a store, even on different servers.

The examples use plain Scala. If your application uses [Ox](#ox) or [ZIO](#zio), you can run the same model with either library.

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

Use `Store.inMemory()` to try the application locally. Each call creates a fresh store. To keep orders across restarts, use one of the [supported stores](./stores.md). For another database, implement the [store interface](https://github.com/ghostdogpr/puredomain/blob/main/runtime/src/main/scala/puredomain/runtime/Store.scala).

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

A successful checkout gives Ann a receipt once the runtime saves the order and the work it triggered. The [payment policy](./policies.md) may still be waiting for the bank. To answer with the policy's result, repeat a query with a short pause between reads until the status is final or the request times out.

Each command commits independently, even inside a single `Abort` block. To change several instances together, [send a transaction](./transactions.md).

## Reading the result

Use a [query](./aggregates.md#queries) to ask the order for its current status. To see how many boxes the shop has sold across all orders, [read the view](./views.md#reading-a-view).

```scala ignore
val status = Abort { shop.query(Order.status(order), ann) }
val stock = shop.query(Inventory.stock(Sku("tea")))
val sales = shop.read(Sales(Sku("tea")))
```

`Order.status` rejects Ann's request if she asks about Bob's order. `Inventory.stock` needs no context and has `Nothing` as its rejection type, so it returns an `Int` without `Abort`. `read` also returns its value directly, though the view may still be processing recent sales.

## Retrying a request

The order id (`"42"`) identifies the order. The command id (`"req-7"`) identifies one checkout request. Generate it once per request and keep it across network retries. The [shop server](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/app/src/main/scala/shop/app/Endpoints.scala) takes it from the `Idempotency-Key` header.

Suppose Ann tried to check out an empty order, then added tea. What happens if the client sends checkout again?

| Request on order 42 | Result |
| --- | --- |
| Ann retries `CheckOut` with `req-7` | She gets the original `EmptyOrder` rejection, even though the order now contains tea. |
| Ann sends `CheckOut` with a fresh id | The shop decides the command against the current order. |
| Bob uses `req-7`, or Ann uses it for a different command | The runtime throws `IdReuse` and doesn't apply the command. |

The runtime stores the outcome of each identified command on that instance. Order 43 can use `req-7` independently of order 42. Without a command id, every call is a new request.

On a retry, PureDomain compares the command and context with the saved ones. Each matches if it's equal with Scala's `==` or has the same JSON. When both match, the runtime returns the original reply or rejection without applying the command again.

### How long an id stays valid

By default, outcomes expire 7 days after the first send. Every runtime removes expired outcomes from its store about once a minute. They never expire in `TestRuntime`. [Deleting an instance](#deleting-an-instance) removes its command outcomes even if they haven't expired.

Once the runtime removes the outcome, PureDomain treats the id as new and decides the command against the current state. The same command can take effect twice, and a different command or context no longer causes `IdReuse`.

With `import scala.concurrent.duration.*`, use `Runtime(Shop, store, Settings(keepOutcomes = 30.days), payments)` for 30 days. `ZioRuntime.layer` takes the same settings. Each outcome keeps the limit set when it was saved. With `keepOutcomes = Duration.Inf`, the outcomes that this runtime saves never expire.

`keepOutcomes` doesn't apply to commands a policy sends. The runtime keeps their outcomes while the policy retries the event and while you can replay it as a [dead letter](./policies.md#dead-letters). It removes them when the policy finishes handling the event, you drop the dead letter or you delete the instance that emitted the event.

## Concurrent commands

If Ann and Bob both try to reserve the last box of tea, only one succeeds. Within one runtime, commands to the same instance take turns. Across runtimes, both might see one box left. If Ann's reservation commits first, the runtime handling Bob's request detects the change and repeats the decision against the new stock of zero.

A decision can run several times before it commits. Keep side effects in [capabilities](./policies.md#capabilities) so a repeated decision can't charge a customer twice.

If many requests compete for the same instance, route them to one server by instance id. Commands sent by policies can still conflict, so the runtime checks the version either way. If warehouses can decide independently, consider tracking stock per product and warehouse.

## Handling failures

The direct runtime throws a `RuntimeFailure` when it can't complete an operation. These exceptions reach the caller even inside `Abort`.

| Failure | What to do |
| --- | --- |
| `StoreFailure` | The store couldn't confirm the operation. Only retry a command automatically if you sent it with an id. |
| `CodecFailure` | Check the value and its [JSON format](./deploying-changes.md#testing-stored-values). The runtime couldn't write or read it, or the store refused it. |
| `IdReuse` | The command id [was already used](#retrying-a-request) for another command or context. If your server takes the id from its clients, answer with HTTP status 422. |
| `RebuildInProgress` | The runtime is building the [view](./views.md#while-the-view-is-being-built) or [list by key](./deploying-changes.md#lists-by-key) identified by `name`. Retry the read later. |

::: warning Retrying after a store failure
The store may have saved the command before the connection failed. If you supplied an id, retry with the same command, context and id [while the store keeps the outcome](#retrying-a-request). Without an id, retrying `AddItem` can add the same boxes twice.
:::

A `send` whose thread is interrupted while it waits for [its turn](#concurrent-commands) throws an `InterruptedException`, and the command isn't applied.

Exceptions thrown by your command or query reach the caller unchanged. For failures in background work, check the JDK `System.Logger` named `puredomain.runtime` and the model's [dead letters](./policies.md#dead-letters).

## Monitoring background work

`shop.lag(Fulfillment)` returns the age of the oldest event the policy hasn't finished handling. You can report this duration to your existing monitoring tool and set an alert, for example when the delay exceeds three minutes.

`shop.lag(Sales)` measures the same delay for the view. It doesn't track the [initial build](./views.md#while-the-view-is-being-built).

For an aggregate, `lag` measures how late its [scheduled commands](./time-and-deadlines.md#scheduling-a-command) are. If two cancellations are 10 and 40 seconds late, `shop.lag(Order)` returns 40 seconds.

Each call covers all servers that share the store and returns zero when nothing is late. Work still counts while it runs or waits for a retry. [Dead letters](./policies.md#dead-letters) don't count.

## Deleting an instance

To remove a customer's contact details from a `Profile` aggregate, call `shop.delete(Profile, ann)` from the application. Commands, policies and transactions can't delete instances.

| Data | What happens on deletion |
| --- | --- |
| State, event history and [snapshot](./event-sourcing.md#snapshots) | The runtime removes them. The next request starts from `initial`. |
| [Lists of instances](./aggregates.md#listing-instances) | The instance disappears from every list. |
| Scheduled commands, [dead letters](./policies.md#dead-letters) and saved command outcomes for this instance | The runtime removes them too. Transaction outcomes remain until they expire. |
| Views | Views finish processing the instance, including any pending `fill`, and keep their values. A [new or rebuilt view](./views.md#adding-or-changing-a-view) gets nothing from the deleted instance. |
| Policies | The runtime drops pending events. A policy already running can still make an external call. |

::: warning The instance id stays in the store
Keep personal data out of ids and [events](./aggregates.md#emitting-events). Other instances' dead letters can still contain events or commands about Ann.
:::

`Runtime` and [`TestRuntime`](./test-runtime.md#testing-a-retry) return once deletion finishes. On [`ZioRuntime`](#zio), the effect succeeds at that point. If deletion fails, call `delete` again.

### Clearing a view before deletion

To reset Ann's value in a view, have a `Close` command emit `Closed` and add this case to the view's `from(Profile)` block.

```scala ignore
case (customer, Profile.Event.Closed) => set(customer)(initial)
```

The view still lists her id with `initial`. If a policy must send a confirmation email on `Closed`, wait for it to finish before deleting the profile. Otherwise you can delete it as soon as `Close` succeeds.

```scala ignore
shop.send(Profile(ann, Profile.Command.Close))
shop.delete(Profile, ann)
```

During a [rolling deployment](./deploying-changes.md#background-work-during-a-rollout), `delete` only handles work for the views and policies in the server's own version of the model.

## Ox

With Ox, register the runtime with `useCloseableInScope` in the application's `Ox` scope. The [direct shop server](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/app/direct/src/main/scala/shop/app/ShopApp.scala) acquires the pool, runtime and server in that order so they close in reverse order.

Policies run on the runtime's own threads. If a capability needs to fork work, open a scope with `supervised` inside the capability.

## ZIO

Opening a store checks its tables synchronously. Use `ZIO.attemptBlocking` when you create it, for example `ZIO.attemptBlocking(PostgresStore(pool))`.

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
