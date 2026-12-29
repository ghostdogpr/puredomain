# Core concepts

PureDomain is a Scala 3 library for writing, testing and running business rules. You describe the decisions your application makes. The **runtime** stores the results and coordinates concurrent requests.

Consider an [online shop](./shop-checkout.md) with one box of tea left. Ann and Bob both put it in their baskets and check out. Both get receipts. Only one can buy the tea.

## Who decides?

A **command** asks for a change. An [aggregate](./aggregates.md) owns the state needed to accept or reject it. Each instance has an id and handles its own commands as if they arrived one at a time.

The shop needs two separate decisions.

| Question | Who decides? | Command |
| --- | --- | --- |
| Can Ann place this order? | `Order` for Ann's order id | `CheckOut` |
| Is there enough tea? | `Inventory` for the product code `tea` | `Reserve` |

Ann and Bob have different orders, so both can check out. Their reservations go to the same inventory instance. If Ann reserves the last box first, `Inventory` rejects Bob's request.

The shop can [run on several servers](./runtime.md#concurrent-commands) that share a [Postgres store](./postgres.md). Even if different servers handle the two reservations at the same time, only one can succeed.

## What does a command do?

Here's the checkout rule in [Order.scala](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/domain/src/main/scala/shop/Order.scala).

```scala
private def checkOut(): Decide[CheckoutError, Receipt] = {
  mustBeOpenToCustomer
  ensure(state.items.nonEmpty, EmptyOrder(id))
  update(_.checkOut)
  emit(Event.Placed(context, state.quantities, state.total))
  schedule(30.minutes)(Command.Cancel("unpaid"))
  Receipt(id, context, state.items, state.total)
}
```

The application supplies the customer as the request's **context**. The order checks that this customer can edit it and that the basket contains items. If either check fails, the caller gets a reason and nothing changes.

On success, `update` marks the order as placed. An **event** records what happened. Here, `Placed` includes the customer, the quantities and the total. The order also [schedules a cancellation](./time-and-deadlines.md) in case it remains unpaid.

The runtime saves the changes and pending work together. The receipt confirms that the shop accepted the order. Payment can still be pending.

## What happens after checkout?

Two parts of the shop react to `Placed` in the background.

- A [view](./views.md) keeps data ready for a particular lookup. `Orders` adds the order to the customer's list.
- A [policy](./policies.md) takes action. `Fulfillment` asks inventory to reserve the items. If it succeeds, it calls the bank through `Payments`, a **capability** the application implements.

For Ann, the policy records payment. For Bob, it cancels the order because the tea is out of stock. A [query](./aggregates.md#queries) reads the current status of one order without changing it. The customer's list can take a moment to catch up.

## How the parts fit together

A **model** lists the parts that run together. The shop lists its aggregates first, then the views and policies that receive their events. `Delivery` tracks an order through a [state machine](./state-machines.md), and `Sales` counts the items sold.

```scala
val Shop = Model(Inventory, Order, Delivery)(Sales, Orders, Fulfillment)
```

`Shop.mermaid` generates this diagram as [Mermaid](https://mermaid.js.org) text. Follow the arrows out of `Order` to see who receives its events, then out of `Fulfillment` to see what it can call.

<img src="./images/shop.svg" width="562" style="margin: 1.5rem auto" alt="Inventory sends events to Sales. Order sends events to Orders and Fulfillment. Delivery also sends events to Fulfillment, which can send commands to all three aggregates and call Payments." />

You can start with a single aggregate, such as `Model(Order)`. Scala's safe mode helps keep database calls and other side effects out of the rules.

## How does the application use the model?

PureDomain runs inside your application. You choose a store and the [runtime](./runtime.md) loads and saves the data for you. You can test the same model [in memory](./test-runtime.md).

You decide how clients interact with the model. The shop's [HTTP endpoint](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/app/direct/src/main/scala/shop/app/ShopRoutes.scala) turns a checkout request into a `CheckOut` command and sends the receipt back as JSON. A command-line tool could send the same command and print the receipt.

## How do you check a rule?

A test can follow Ann and Bob through checkout. An [invariant](./invariants.md) describes what must hold across *every* sequence of commands. For example, once an order is paid, even a scheduled cancellation must leave it unchanged.

```scala
onCommand("a paid order never changes") {
  case _ if before.isPaid => after == before
}
```

In a test, `Shop.check()` tries sample command sequences on each aggregate. If it finds a violation, it shows the steps that led to it.

[Build a bank account](./getting-started.md) to try one aggregate and check that its balance never goes negative. To see the whole shop in action, [run Ann and Bob's checkout](./shop-checkout.md).
