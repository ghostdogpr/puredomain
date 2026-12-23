# Policies

A **policy** reacts to [events](/events-and-views) by sending commands to aggregates or calling external services. Use one when a change in one part of the business calls for action elsewhere.

In the [example shop](https://github.com/ghostdogpr/crucible/blob/main/examples/domain/src/main/scala/shop/Fulfillment.scala), `Order` decides whether a customer can check out. Once it accepts `CheckOut`, it emits `Placed` and returns a receipt. The `Fulfillment` policy reserves stock and charges the customer.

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

Return outcomes the policy can act on as values. A declined card is a `Payment.Declined` with a reason. If the bank doesn't answer, the implementation should time out and throw so the runtime can try again. The `CallKey` identifies the same call across [retries](#retries).

## Handling events

Name the capabilities in the policy's type. `Policy[Payments]` can call `Payments.charge` and `Payments.refund`. Use `Policy[Unit]` if the policy only sends commands, or a tuple such as `Policy[(Payments, Mail)]` if it needs several services.

As in a [view](/events-and-views#defining-a-view), `from` supplies the instance id and the event. `orElse` lets the same policy react to several aggregates. Here are the delivery cases in `Fulfillment`.

```scala
object Fulfillment extends Policy[Payments] {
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

Each [delivery event](/state-machines#states-and-commands) carries the payment id, so the policy can issue the refund directly.

Only the first matching case runs. If no case matches, the policy ignores the event.

Keep calls and commands in the case body. If you charge a card in an `if` guard, the charge can go through even when the guard returns `false`.

## Sending commands

Inside a policy, `send` waits for the aggregate to decide the command. It returns `Right(reply)` on success or `Left(reason)` on refusal. Each command takes effect independently, so a later failure leaves earlier changes in place.

The first case in `from(Order)` tries to reserve every item. `items.find` stops at the first refusal. If all the reservations succeed, the shop charges the customer.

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
            Payments.refund(id)
        case Payment.Declined(reason) =>
          send(Order(order, Cancel(reason)), customer)
      }
  }
```

`Inventory` takes no [context](/aggregates#identity-and-context). `Order` needs a `Customer`, so `Placed` carries the customer who checked out. The policy passes that customer to `Pay` and `Cancel`.

At checkout, the shop [schedules a cancellation](/time-and-deadlines#when-the-deadline-arrives) if the order is still unpaid after 30 minutes. That deadline can pass while the bank processes the payment. If the bank approves the charge but the order refuses `Pay`, the policy refunds the customer.

A refusal doesn't trigger a retry. If the policy needs to act on a refusal, check the result of `send`. When a case ends with `send`, as it does for a declined card, the policy ignores the result.

## Handling the outcome

When `Order` accepts `Pay` or `Cancel`, it emits a new event. Two more cases in `from(Order)` handle the outcome.

```scala
case (order, Order.Event.Paid(customer, items, payment)) =>
  items.keys.foreach { sku =>
    send(Inventory(sku, Sell(order)))
  }
  send(
    Delivery(order, Delivery.Command.Prepare(payment)),
    customer
  )
case (order, Order.Event.Cancelled(items, _))            =>
  items.keys.foreach { sku =>
    send(Inventory(sku, Release(order)))
  }
```

Suppose the shop reserves the tea but runs out of mugs. The `Placed` case sends `Cancel`. The `Cancelled` case then sends `Release` for both products. `Inventory` puts the tea back in stock. Releasing the mugs does nothing because the shop never reserved them.

## Running a policy

List the policy alongside the views in the second argument list of `Model`. Include every aggregate it listens to or sends commands to in the first list.

```scala
val Shop = Model(Inventory, Order, Delivery)(Sales, Fulfillment)
```

A new policy receives events from commands handled by runtimes that include it. Adding a policy to the model doesn't replay past events, even for an event-sourced aggregate.

Supply the implementation when you create the runtime, as in `Runtime(Shop, store, BankPayments(bank))`. The runtime uses the first implementation it finds for each capability and refuses to start if one is missing.

In tests, pass a fake with `TestRuntime(Shop, payments)`. `TestRuntime.send` runs the policies due now before returning. Use `shop.advance(1.second)` to move the test clock forward and run retries that become due.

## Retries

If an exception escapes a policy, the runtime retries the event **from the start**. This can also happen after a crash. Suppose the bank charges the customer but its reply never arrives. The payment implementation times out and throws.

| Step on the next attempt | What happens |
| --- | --- |
| Reserve stock | Each repeated reservation gets its original reply. The shop doesn't reserve the items twice. |
| Charge the card | The implementation runs again with the same key. It must return the original payment id. |
| Record payment | The policy can now send `Pay` with that id. |

The [shop's payment implementation](https://github.com/ghostdogpr/crucible/blob/main/examples/app/direct/src/main/scala/shop/app/Bank.scala) passes `call.key` to the bank as an idempotency key. That lets the bank recognise a repeated request and return the original payment id. Crucible supplies the key. The provider or your implementation must prevent duplicate charges.

### Keeping keys stable

Crucible assigns keys by position. Make the same calls and send the same commands in the same order on every attempt, including after a deployment. Inserting a call before `charge` shifts its key, so the bank could treat a retry as a new charge.

Sending a different command or context to the same instance in the same position makes the event a [dead letter](#dead-letters) immediately. Sending to a different instance can change both instances.

If you extract a helper that sends commands or calls a capability, use `Handling[A]` as its return type. For example, a helper that returns the result of `Payments.charge` uses `Handling[Payment]`. Let Crucible supply each call's `CallKey`. Passing one key into the helper would make all its calls share that key.

## Dead letters

By default, a policy makes up to ten attempts, including the first. It waits one second before retrying, then doubles the delay each time. To change this, set `retries` on the policy. For example, `override val retries = Retries(attempts = 5, first = 1.second, max = 4.seconds)` gives five attempts with waits of one, two, four and four seconds.

While the policy retries, later events from the same instance wait. The policy can still handle events from other instances. After the last failure the runtime sets the event aside with its error as a **dead letter** and moves on.

Inspect `shop.deadLetters` to see what failed. After fixing the cause, use `shop.replay(letter)` to retry the event with the same keys and a fresh set of attempts. Use `shop.drop(letter)` to remove it without retrying.

`Runtime.replay` queues the event and returns without waiting for the policy. `TestRuntime.replay` runs the work due now before returning.

In the [shop tests](https://github.com/ghostdogpr/crucible/blob/main/examples/domain/src/test/scala/shop/ShopStories.scala), the bank stays down long enough for the policy to give up. After 30 minutes the order cancels itself and the stock is released. Replaying the event once the bank recovers charges the customer, but the cancelled order refuses `Pay`. That's when the refund in the `Placed` case matters.
