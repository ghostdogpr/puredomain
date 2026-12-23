# Why Crucible?

Can a customer cancel an order once it's been paid for? In many applications, answering that question means reading an HTTP endpoint, a SQL query and a scheduled job. Changing the answer means finding every place that can update the order.

Crucible brings two familiar ideas together. **Domain-driven design** groups related data and rules into aggregates. **Functional programming** separates pure business decisions from side effects. With Crucible you write those decisions in Scala, have the compiler check their purity and leave persistence and concurrency to the runtime.

## Local reasoning

An order owns its state. A customer can ask to cancel it, and so can a scheduled job. Both requests go through the same command, so you only need to read the order's rules to know when it can be cancelled.

Even if a payment and a cancellation arrive at the same time on different servers, Crucible guarantees the same result as if the order had handled them one after the other. You can reason about one command at a time without writing any locking code.

## Readable code

You describe a decision with a handful of operations. You can check a condition, change the state, announce what happened and schedule a command. Here's the entire checkout in the [example shop](https://github.com/ghostdogpr/crucible/tree/main/examples/domain/src/main/scala/shop).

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

## Compile-time safety

You can read `checkOut` without wondering whether a method it calls charges the customer's card. With [one import](/getting-started#no-side-effects), the compiler checks that your rules are pure. A database call, a request to a payment provider or even a `println` in your rules won't compile.

The types also tell you what each operation can do. A query can read an order but can't change it. A command can only refuse a request for the reasons in its type. If you add a new reason to refuse checkout, the compiler makes you account for it in `CheckoutError`.

## Finding bugs

You can state a rule once and ask Crucible to find a way to break it. The shop has a rule that applies to every command, including any we add in the future.

```scala
onCommand("a paid order never changes") {
  case _ if before.isPaid => after == before
}
```

Suppose someone changes `Cancel` to accept any order that has been checked out. A test that cancels an unpaid order still passes. What about an order that's already been paid for?

Crucible's `check` tries sequences of sample commands and reports the shortest one it finds that breaks a rule. Here's the result with that mistake and samples for a customer buying tea. We've omitted the order's state at each step.

```
Order OrderId(42) breaks "a paid order never changes"
after 4 commands:
  1. Customer(ann): AddItem(Sku(tea),1,Money(450))
  2. Customer(ann): CheckOut
  3. Customer(ann): Pay(pay-42)
  4. Customer(ann): Cancel(changed my mind)
```

A passing check covers the states the samples reached before the search stopped. A failure gives you the exact steps to reproduce the bug.

You can test rules that depend on time, too. In a test, `shop.advance(30.minutes)` moves the clock forward and runs the work that's due. You can check what happens a minute before the deadline and again when it arrives, without waiting.

## Guardrails for AI agents

Ask a coding agent to cancel unpaid orders after 30 minutes. It might write a job that updates the order status directly. Now you have two places to check every time the cancellation rules change.

Crucible narrows the agent's choices. An aggregate decides whether to accept a command, a policy reacts to events and a view keeps data for display. Only the order can change its status.

The agent can reuse the existing cancellation rules by adding one line at checkout.

```scala
schedule(30.minutes)(Command.Cancel("unpaid"))
```

That's one line of business logic to review. If the agent also changes `Cancel` and breaks the rule about paid orders, you can give it the failing sequence above to fix.

## Less infrastructure

Crucible runs inside your application. It handles concurrent updates, scheduling and retries. You don't have to set up a message broker or a workflow engine. Crucible comes with a Postgres store and you can write a store for another database.

When a customer checks out, Crucible saves the order, the deadline and the work triggered by checkout in a single write. If the server crashes just after returning the receipt, another server sharing the store can pick up the work.

If the payment provider times out and the call throws, the runtime retries the policy. Each attempt supplies the same key for the same call. You can pass it to a provider that supports idempotency keys to avoid charging twice. If retries run out, you can inspect the failed work and replay it later.

## When to use Crucible

Crucible is a good fit for applications where business rules matter. Orders, payments, bookings, subscriptions, inventory and approvals are all good examples.

The more rules you have, and the more often they change, the more valuable it becomes to have them in one place, expressed clearly and checked automatically. This is especially useful when several developers or AI agents work on the same codebase.

You can start with a single aggregate. As your application grows, Crucible can also take care of concurrency, deadlines, persistence and coordination with external services.

There are two trade-offs to consider. A command changes one aggregate instance at a time, and you read data by id or through predefined views. If your application mostly reads and writes records, there's less to gain.

[Get started](/getting-started) with a bank account or see how to [model a booking system](/modelling).
