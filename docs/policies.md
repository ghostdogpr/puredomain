# Policies

A **policy** reacts to [events](./events-and-views.md) by sending commands to aggregates or calling external services. Use one when a change in one part of the business calls for action elsewhere.

In the [example shop](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/domain/src/main/scala/shop/Fulfillment.scala), `Order` decides whether a customer can check out. Once it accepts `CheckOut`, it emits `Placed` and returns a receipt. The `Fulfillment` policy reserves stock and charges the customer.

The runtime saves the order and the work for the policy together, then runs the policy in the background. The customer can receive a receipt before the bank has approved the payment.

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

## Handling events

In the header of the policy, name the capabilities it calls and the aggregates or [transactions](./runtime.md#sending-a-transaction) it sends commands to. `Fulfillment` calls `Payments`, and sends commands to `Inventory`, `Order` and `Delivery`. The compiler refuses a call or command to anything else.

As in a [view](./events-and-views.md#defining-a-view), `from` supplies the instance id and the event. `orElse` lets the same policy react to several aggregates. Here are the delivery cases in `Fulfillment`.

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

Only the first matching case runs. If no case matches, the policy ignores the event.

Keep calls and commands in the case body. If you charge a card in an `if` guard, the charge can go through even when the guard returns `false`.

## Sending commands

Inside a policy, `send` waits for the aggregate or transaction to decide the command. It returns `Right(reply)` on success or `Left(reason)` on rejection. Each command takes effect independently, so a later failure leaves earlier changes in place.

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
          if (send(Order(order, Pay(id)), customer).isLeft)
            Payments.refund(id)(using key("refund"))
        case Payment.Declined(reason) =>
          send(Order(order, Cancel(reason)), customer)
      }
  }
```

`Inventory` takes no [context](./aggregates.md#identity-and-context). `Order` needs a `Customer`, so `Placed` carries the customer who checked out. The policy passes that customer to `Pay` and `Cancel`.

The shop can [cancel an unpaid order](./time-and-deadlines.md#when-the-deadline-arrives) while the bank processes the payment. If the bank approves the charge but the order rejects `Pay`, the policy refunds the customer. The refund has [its own key](#keeping-keys-stable), since the bank has already received the charge with the other one.

A rejection doesn't trigger a retry. Check the result of `send` if the policy needs to respond. When a case ends with `send`, as it does for a declined card, the policy ignores the result.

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
case (order, Order.Event.Cancelled(items, _))            =>
  items.keys.foreach { sku =>
    send(Inventory(sku, Release(order)))
  }
```

Suppose the shop reserves the tea but runs out of mugs. The `Placed` case sends `Cancel`. The `Cancelled` case then sends `Release` for both products. `Inventory` puts the tea back in stock. Releasing the mugs does nothing because the shop never reserved them.

## Running a policy

Register `Fulfillment` in the [second argument list of `Model`](./events-and-views.md#reading-a-view), alongside `Sales`. The first list must include every aggregate the policy listens to and every aggregate or transaction it sends commands to.

A new policy receives events from commands handled by runtimes that include it. Adding a policy to the model doesn't replay past events, even for an event-sourced aggregate.

Supply the implementation when you create the runtime, as in `Runtime(Shop, store, BankPayments(bank))`. The runtime uses the first implementation it finds for each capability. It fails to start if an implementation is missing, or if the model doesn't list an aggregate that the policy uses.

In tests, [replace the bank with a fake](./testing.md#setting-up-a-test) to simulate an outage and check what happens on the next attempt.

## Drawing a model

`Shop.mermaid` returns a [Mermaid](https://mermaid.js.org) diagram of the whole model as text. It shows what each view and policy listens to, and what the header of each policy or transaction names. The [shop README](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/README.md#shop-diagram) shows how GitHub renders it.

<img src="./images/shop.svg" width="562" style="margin: 1.5rem auto" alt="Inventory sends its events to the Sales view. Order and Delivery send theirs to the Fulfillment policy, which sends commands to Inventory, Order and Delivery, and calls the Payments capability." />

## Retries

By default, if an exception escapes `on`, the runtime retries the event **from the start**. This can also happen after a crash. Suppose the bank charges the customer but its reply never arrives. The payment implementation times out and throws.

| Step on the next attempt | What happens |
| --- | --- |
| Reserve stock | Each repeated reservation gets its original reply. The shop doesn't reserve the items twice. |
| Charge the card | The implementation runs again with the same key. It must return the original payment id. |
| Record payment | The policy can now send `Pay` with that id. |

The [shop's payment implementation](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/app/direct/src/main/scala/shop/app/Bank.scala) passes `call.key` to the bank as an idempotency key. That lets the bank recognise a repeated request and return the original payment id. PureDomain supplies the key. The provider or your implementation must prevent duplicate charges.

The default schedule allows up to ten attempts, including the first. It waits one second before retrying, then doubles the delay each time. The nine waits add up to about eight and a half minutes. To change this, set `retries` on the policy. For example, `override val retries = Retries(attempts = 5, first = 1.second, max = 4.seconds)` gives five attempts with waits of one, two, four and four seconds.

While the policy retries, later events from the same instance wait. The policy can still handle events from other instances.

For each policy, a server handles about 16 events of an aggregate at once. A slow service can therefore delay the other events of the policy that calls it, but not the other policies. If some work must go on when a service is down, put it in another policy.

### Keeping keys stable

When a policy handles an event, all its calls and commands share one key. The key stays the same on every attempt, including after a deployment, so you can add, remove or reorder other calls and commands.

Add a suffix with `key` in two situations.

- **Two calls to the same provider.** The bank may refuse a refund that has the key of a charge, or return the original charge.
- **Two commands to the same instance or transaction.** If both have the same key, the runtime refuses the second one, even when the commands are equal. The policy skips any remaining attempts and goes straight to [`onFailure`](#when-a-policy-gives-up). The same happens if a later attempt sends a different command or context with the same key.

```scala ignore
send(Account(id, Credit(amount)))
send(Account(id, Credit(bonus)))(using key("bonus"))
```

Commands to different instances can share a key, so reserving several products needs no suffix. If a later attempt sends a command to another instance, both instances can change.

::: warning A retry can charge the customer twice
Adding, changing or removing a suffix changes the key. When the policy retries a payment that already went through, the bank may treat it as a new charge. Keep the suffixes of released policies.
:::

If you extract a helper that sends commands or calls a capability, use `Handling[A]` as its return type. For example, a helper that returns the result of `Payments.charge` uses `Handling[Payment]`. If a case calls the helper twice, give it a suffix to pass to `key`.

## When a policy gives up

If the last attempt fails or is interrupted, the runtime passes the original event to `onFailure`. Anything `on` already did still stands. A rejected command returns a `Left` for `on` to handle and doesn't trigger `onFailure` by itself.

If a server loses contact with the store while handling an event, another server can take over within about 10 seconds. Before then, the first server interrupts the attempt so it can't send another command or start another call to a capability. Unless it was the last attempt, the runtime tries again with the same key without counting the interruption as a failure.

Suppose the shop uses a separate service for returns that doesn't support idempotency keys. If it issues a refund but the reply never arrives, trying again could refund the customer twice. With `Retries.none`, the runtime runs `on` at most once per event, even after a crash.

That setting applies to the whole policy. To use it just for returned parcels, move the `Returned` case out of `Fulfillment` and into a separate policy. Register the new policy alongside `Fulfillment`. If the shop is already live, [pause returns during the rollout](./deploying-changes.md#background-work-during-a-rollout) to avoid issuing a refund twice or missing it altogether.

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

Disable automatic retries in the refund client too. A crash could happen before the call reaches the service or after it pays out. Staff can check the service's records before deciding whether to issue the refund.

`onFailure` has a separate key and uses `Retries.default`, even when `on` uses `Retries.none`. The implementation of `Reviews.flag` should use its key to avoid opening two reviews for the same refund.

## Dead letters

If `onFailure` has no matching case or runs out of attempts, the runtime sets the event aside with its error as a **dead letter** and moves on. The shop's `Fulfillment` policy uses the default `onFailure`, which has no cases.

Inspect `shop.deadLetters` to see what failed. After fixing the cause, use `shop.replay(letter)` to run `on` again with the same keys and a fresh set of attempts. **Replaying an event can repeat a call even with `Retries.none`.** Use `shop.drop(letter)` to remove it without retrying.

`Runtime.replay` queues the event and returns without waiting for the policy. `TestRuntime.replay` runs the work due now before returning.

In the [shop tests](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/domain/src/test/scala/shop/ShopStories.scala), the bank stays down long enough for the policy to give up. By the time the bank recovers, the order has been cancelled. Replaying the event charges the customer, but the cancelled order rejects `Pay`. That's when the refund in the `Placed` case matters.
