# Policies

A **policy** reacts to [events](./aggregates.md#emitting-events) by sending commands or calling external services. Use a policy to run **side effects**, such as charging a card or sending a confirmation email, after the runtime saves a decision.

In the [shop](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/domain/src/main/scala/shop/Fulfillment.scala), checkout emits `Placed`. The runtime saves the order and the policy's work together. It then runs `Fulfillment` in the background, so checkout can return before the bank answers.

`Fulfillment` sends commands to reserve stock. If every reservation succeeds, it calls `Payments.charge`. Your application supplies the code that talks to the bank and [prevents duplicate charges on retries](#retries).

## Capabilities

A **capability** describes what a policy can ask an external service to do. Define it in the domain as a trait with a companion object that extends `Capability`. The shop needs two operations from its payment provider.

```scala
trait Payments {
  def charge(
    order: OrderId,
    customer: Customer,
    amount: Money
  )(using CallKey): Payment
  def refund(payment: String)(using CallKey): Unit
}

enum Payment {
  case Charged(id: String)
  case Declined(reason: String)
}

object Payments extends Capability[Payments]
```

Return outcomes the policy can act on as values. A declined card is a `Payment.Declined` with a reason. If the bank doesn't answer, the implementation should time out and throw so the runtime can try again. The `CallKey` is the same each time the runtime [tries the event again](#retries).

If the implementation throws for a request the bank will always refuse, the policy makes ten attempts over about nine minutes by default. Later events from the same order wait in that policy until it [gives up](#when-a-policy-gives-up).

## Handling events

List the capabilities, aggregates and [transactions](./transactions.md) the policy can call in its header. The compiler rejects calls to anything else.

As in a [view](./views.md#defining-a-view), `from` supplies the instance id and the event. `orElse` lets the same policy react to several aggregates. Here are the delivery cases in `Fulfillment`.

```scala
object Fulfillment extends Policy(Payments, Inventory, Order, Delivery) {
  import Inventory.Command.{Release, Reserve, Sell}
  import Order.Command.{Cancel, Pay}

  val on = from(Order) {
    // Order cases shown below.

  } orElse from(Delivery) {
    case (_, Delivery.Event.Cancelled(payment)) =>
      Payments.refund(payment)
    case (_, Delivery.Event.Lost(payment))      =>
      Payments.refund(payment)
    case (_, Delivery.Event.Returned(payment))  =>
      Payments.refund(payment)
  }
}
```

Each [delivery event](./state-machines.md#states-and-commands) carries the payment id, so the policy can issue the refund directly.

Only the first matching case runs. A policy ignores unmatched events. Keep calls and commands in the case body. Charging a card in an `if` guard could charge the customer even if the guard returns `false`.

## Sending commands

Inside a policy, `send` waits for the aggregate or transaction to decide the command. It returns `Right(reply)` on success or `Left(reason)` on rejection. Each command takes effect independently, so a later failure leaves earlier changes in place. To change several instances in one operation, use a [transaction](./transactions.md).

The first case in `from(Order)` tries to reserve every item. `items.find` stops at the first rejection. If all the reservations succeed, the shop charges the customer.

```scala
case (order, Order.Event.Placed(customer, items, total)) =>
  val missing = items.find { (sku, quantity) =>
    send(Inventory(sku, Reserve(order, quantity))).isLeft
  }
  missing match {
    case Some((sku, _)) =>
      send(
        Order(order, Cancel(s"${sku.value} is out of stock")),
        customer
      )
    case None           =>
      Payments.charge(order, customer, total) match {
        case Payment.Charged(id)      =>
          if (send(Order(order, Pay(id)), customer).isLeft) Payments.refund(id)
        case Payment.Declined(reason) =>
          send(Order(order, Cancel(reason)), customer)
      }
  }
```

`Inventory` takes no [context](./aggregates.md#identity-and-context). `Order` needs a `Customer`, so `Placed` carries the customer who checked out. The policy passes that customer to `Pay` and `Cancel`.

The shop can [cancel an unpaid order](./time-and-deadlines.md#when-the-deadline-arrives) while the bank processes the payment. If the bank approves the charge but the order rejects `Pay`, the policy refunds the customer. The shop's implementation of `Payments`, `BankPayments`, gives the refund [its own key](#keeping-keys-stable).

A rejection doesn't trigger a retry. Check the result of `send` if the policy needs to respond. When a case ends with `send`, the policy ignores its result.

Use `Handling[A]` for helpers that send commands or call capabilities. For example, a helper returning the result of `Payments.charge` uses `Handling[Payment]`.

## Handling the outcome

When `Order` accepts `Pay` or `Cancel`, it emits a new event. Two more cases in `from(Order)` handle the outcome.

```scala
case (order, Order.Event.Paid(customer, items, payment)) =>
  items.keys.foreach { sku =>
    send(Inventory(sku, Sell(order)))
  }
  send(
    Delivery(order, Delivery.Command.Prepare(payment, customer)),
    Warehouse
  )
case (order, Order.Event.Cancelled(_, items, _))         =>
  items.keys.foreach { sku =>
    send(Inventory(sku, Release(order)))
  }
```

Suppose the shop reserves the tea but runs out of mugs. The `Placed` case sends `Cancel`. The `Cancelled` case then sends `Release` for both products. `Inventory` puts the tea back in stock. Releasing the mugs does nothing because the shop never reserved them.

## Running a policy

Register `Fulfillment` alongside the views in the [second argument list of `Model`](./core-concepts.md#how-the-parts-fit-together). Include every aggregate and transaction the policy uses in the first list.

Pass the payment implementation to `Runtime(Shop, store, BankPayments(bank))`. The runtime uses the first implementation it finds for each capability. Missing implementations or aggregates prevent startup. In tests, [supply a fake bank](./test-runtime.md#setting-up-a-test).

A new policy only receives events from runtimes that include it. It never replays past events automatically, even for an event-sourced aggregate. See [how to roll out a policy](./deploying-changes.md#background-work-during-a-rollout).

## Retries

By default, if an exception escapes `on`, the runtime retries the event **from the start**. This can also happen after a crash. Suppose the bank charges the customer but its reply never arrives. The payment implementation times out and throws.

| Step on the next attempt | What happens |
| --- | --- |
| Reserve stock | Each repeated reservation gets its original reply. The shop doesn't reserve the items twice. |
| Charge the card | The implementation runs again with the same key. It must return the original payment id. |
| Record payment | The policy can now send `Pay` with that id. |

The [shop's payment implementation](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/app/direct/src/main/scala/shop/app/Bank.scala) passes `call.key` to the bank as an idempotency key. The provider or your implementation must recognise the key to prevent duplicate charges.

### Retry schedule

The default is ten attempts over about nine minutes, including the first call. The delay starts at one second and doubles after each failure. To allow five attempts with waits of one, two, four and four seconds, set this on the policy.

```scala ignore
override val retries = Retries(attempts = 5, first = 1.second, max = 4.seconds)
```

If the service might be offline overnight, use `Retries.default.copy(attempts = Int.MaxValue)`. This allows over two billion attempts per event. The delay grows to ten minutes, so a payment can wait that long after the service recovers unless you set a lower `max`.

With a persistent store such as [Postgres](./postgres.md), the runtime resumes unfinished work after a crash. You don't need a separate queue or a retry loop around the capability call.

Later events from the same instance wait for the retry. The policy can still handle events from other instances.

By default, a policy handles up to 16 events at once per server. Raise `parallelism` if calls to a slow service hold up other events, or lower it if the service limits concurrent calls.

```scala ignore
override val parallelism = 100
```

Calls to a slow service can block the whole policy, so put unrelated work that must continue during an outage in a separate policy.

### Keeping keys stable

`send` takes no key. While a policy handles an event, the runtime numbers the commands separately for each instance or transaction. Even if two commands are identical, the runtime applies each once and returns its original result on a retry.

If a retry sends a different command or context at the same position, the runtime refuses the send and the policy goes straight to [`onFailure`](#when-a-policy-gives-up). This can happen if a deployment reorders commands to one instance between attempts.

By default, a policy's capability calls for one event share a `CallKey`. If a provider needs a different key for each operation, the capability implementation adds a suffix. `BankPayments` uses `call.key` for the charge and `call("refund").key` for the refund.

If the policy calls the same method twice and the implementation would use the same key for both calls, add `(using key("second"))` to the second call.

::: warning A retry can charge the customer twice
Keep suffixes stable across deployments, both in policies and in capability implementations. If the key changes, the bank may treat a retry as a new charge.
:::

## When a policy gives up

If the last attempt fails or is interrupted, the runtime passes the original event to `onFailure`. Earlier commands and external calls still stand. A rejected command alone doesn't trigger `onFailure`.

If a server loses contact with the store, it interrupts the attempt. Another server can take over within about ten seconds. Unless this was the final attempt, the interruption doesn't count as a failure. Capability calls retain their keys.

### Services without idempotency keys

If a refund service can't recognise a repeated request, a lost reply can lead to a second refund. Set `retries` to `Retries.none` to run `on` at most once per event, even after a crash. Disable retries in the client too. Use `onFailure` to flag uncertain refunds for review.

This setting applies to the whole policy. To limit it to returns, move the `Returned` case out of `Fulfillment` and register a separate policy. In a live shop, [pause returns during the rollout](./deploying-changes.md#background-work-during-a-rollout).

::: details Example of a refund policy with manual review

```scala ignore
trait Returns {
  def refund(payment: String)(using CallKey): Unit
}

object Returns extends Capability[Returns]

trait Reviews {
  def flag(payment: String)(using CallKey): Unit
}

object Reviews extends Capability[Reviews]

object ReturnRefunds extends Policy(Returns, Reviews) {
  override val retries = Retries.none

  val on = from(Delivery) {
    case (_, Delivery.Event.Returned(payment)) =>
      Returns.refund(payment)
  }

  override val onFailure = from(Delivery) {
    case (_, Delivery.Event.Returned(payment)) =>
      Reviews.flag(payment)
  }
}
```

A crash could happen before the call reaches the service or after it pays out. Staff can check the service's records before issuing a refund. `Reviews.flag` should use its key to avoid opening two reviews.
:::

`onFailure` has a separate key and uses `Retries.default`, even when `on` uses `Retries.none`.

## Dead letters

If `onFailure` has no matching case or runs out of attempts, the runtime sets the event aside with its error as a **dead letter** and moves on. The shop's `Fulfillment` policy uses the default `onFailure`, which has no cases.

Inspect `shop.deadLetters` to see what failed. After fixing the cause, use `shop.replay(letter)` to run `on` again with the same keys for capability calls and a fresh set of attempts. **Replaying an event can repeat a call even with `Retries.none`.** Use `shop.drop(letter)` to remove it without retrying.

`Runtime.replay` queues the event and returns without waiting for the policy. `TestRuntime.replay` runs the work due now before returning.

In the [shop tests](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/domain/src/test/scala/shop/ShopStories.scala), the bank stays down long enough for the policy to give up. By the time the bank recovers, the order has been cancelled. Replaying the event charges the customer, but the cancelled order rejects `Pay`. That's when the refund in the `Placed` case matters.
