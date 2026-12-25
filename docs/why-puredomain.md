# Why PureDomain?

PureDomain keeps the rules for each business decision in one place. You can read them in a few lines of Scala, change them without touching the storage code and ask PureDomain to find mistakes your tests missed.

The library combines two familiar ideas. **Domain-driven design** groups related data and rules into aggregates. **Functional programming** separates pure business decisions from side effects. With PureDomain you write those decisions in Scala, have the compiler check their purity and leave persistence and concurrency to the runtime.

## Local reasoning

An aggregate owns its state. To understand when a particular change is allowed, you can read the rules in that aggregate, even if several parts of the application can request the change.

In the [example shop](https://github.com/ghostdogpr/puredomain/tree/main/examples/shop/domain/src/main/scala/shop) that comes with PureDomain, an order can be cancelled if an item is out of stock or if the customer hasn't paid after 30 minutes. Both paths use the same `Cancel` command, so you can change the cancellation rules in one place.

Even if a payment and a cancellation arrive at the same time on different servers, PureDomain guarantees the same result as if the order had handled them one after the other. You can reason about one command at a time without writing any locking code.

## Readable code

A handful of operations let you check a condition, change the state, announce what happened and schedule a command. Here's the shop's entire checkout rule.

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

You can see who can check out, what the customer gets back and even how long they have to pay. If the shop decides to give customers an hour, you know where to make the change.

If you've done event storming, you'll recognise the aggregates, commands, events and policies from your board in the code.

## Diagrams from the code

PureDomain can [draw a diagram from your code](./policies.md#drawing-a-model) that shows how the parts of your business work together. Here's the shop.

<img src="./images/shop.svg" width="562" style="margin: 1.5rem auto" alt="Inventory sends its events to the Sales view. Order and Delivery send theirs to the Fulfillment policy, which sends commands to Inventory, Order and Delivery, and calls the Payments capability." />

When an order is placed, the `Fulfillment` policy asks `Inventory` to reserve the items. If they're available, it charges the customer and tells `Order` that the customer has paid. You can follow the arrows to see which parts depend on each other.

A [state machine](./state-machines.md) has its own diagram, which shows how a delivery goes from the warehouse to the customer.

## Compile-time safety

You can read `checkOut` without wondering whether a method it calls charges the customer's card. With [one import](./getting-started.md#no-side-effects), the compiler checks that your rules are pure. A database call, a request to a payment provider or even a `println` in your rules won't compile.

The types also tell you what each operation can do. A query can read an order but can't change it. A command's type lists every possible reason for rejection. If you add a new reason to reject checkout, the compiler makes you account for it in `CheckoutError`.

## Finding bugs

You can state a rule once and ask PureDomain to find a way to break it. The shop has a rule that applies to every command, including any we add in the future.

```scala
onCommand("a paid order never changes") {
  case _ if before.isPaid => after == before
}
```

Suppose someone changes `Cancel` to accept any order that has been checked out. A test that cancels an unpaid order still passes. What about an order that's already been paid for?

[`check`](./invariants.md#searching-for-a-violation) tries sequences of commands. Here's what it finds with that change and a few samples from the shop, omitting the state after each step.

```
Order OrderId(42) breaks "a paid order never changes" after 4 commands:
  1. Customer(ann): AddItem(Sku(tea),1,Money(450))
  2. Customer(ann): CheckOut
  3. Customer(ann): Pay(pay-42)
  4. Customer(ann): Cancel(changed my mind)
```

A passing check covers the states the samples reached before the search stopped. A failure gives you the exact steps to reproduce the bug.

You can test rules that depend on time, too. In a test, `shop.advance(30.minutes)` moves the clock forward and runs the work that's due. You can check what happens a minute before the deadline and again when it arrives, without waiting.

## Guardrails for AI agents

PureDomain makes an agent's changes easier to review by limiting what each part of the code can do. An aggregate decides whether to accept a command, a policy reacts to events and a view keeps data for display. In the shop, only `Order` can change an order's status. If an agent tries to update the order from a query, the compiler rejects the change.

Take the 30-minute deadline. If the shop already has a `Cancel` command, an agent can add the deadline by scheduling that command at checkout.

```scala
schedule(30.minutes)(Command.Cancel("unpaid"))
```

That's one line of business logic to review. If the agent also changes `Cancel` and breaks the rule about paid orders, you can give it the failing sequence above to fix.

## Less infrastructure

PureDomain runs inside your application. It handles concurrent updates, scheduling and retries. You don't have to set up a message broker or a workflow engine. PureDomain comes with a Postgres store and you can write a store for another database.

When a customer checks out, PureDomain saves the order, the deadline and the work triggered by checkout in a single write. If the server crashes just after returning the receipt, another server sharing the store can pick up the work.

If the payment provider times out and the call throws, the runtime retries the policy. Each attempt supplies the same key. You can pass it to a provider that supports idempotency keys to avoid charging twice. If the provider has no way to recognise a repeated charge, you can [make a single attempt and flag the payment for review](./policies.md#when-a-policy-gives-up).

## When to use PureDomain

PureDomain is a good fit for applications where business rules matter. Orders, payments, bookings, subscriptions, inventory and approvals are all good examples.

The more rules you have, and the more often they change, the more valuable it becomes to have them in one place, expressed clearly and checked automatically. This is especially useful when several developers or AI agents work on the same codebase.

You can start with a single [aggregate](./aggregates.md). As your application grows, PureDomain can also take care of concurrency, deadlines, persistence and coordination with external services.

There are two trade-offs to consider. A command changes one aggregate instance at a time, and you read data by id or through predefined views. If your application mostly reads and writes records, there's less to gain.

[Get started](./getting-started.md) with a bank account or see how to [model a booking system](./modelling.md).
