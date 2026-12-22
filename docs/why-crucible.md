# Why Crucible?

In many applications, business logic is spread everywhere: a check in an endpoint, another one in a SQL query, a scheduled job that updates a status. To find out when an order can be cancelled, you have to read all of them, and nothing prevents new code from updating an order without respecting its rules.

Two well-known ideas help here. Domain-driven design groups related data and rules into isolated **aggregates**, and functional programming separates **pure business logic** from side effects. Crucible combines the two, checks the separation at compile time and takes care of persistence and concurrency at runtime.

## Local reasoning

With Crucible, an aggregate such as an order owns its data, and the rest of your code has no way to change it. To know whether an order can be cancelled, you only have to read its own rules. If a payment and a cancellation arrive for the same order at the same time, Crucible guarantees the same result as if they had arrived one after the other.

If you've done event storming, the aggregates, commands, events and policies of your board are also those of your code.

## Readable code

You write rules with a handful of operations: check a condition, change the state, emit an event, schedule a command. There is no I/O or persistence in between, so the code stays very close to how you would describe the business. Here is the checkout of an online shop:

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

Even the cancellation of unpaid orders is there, while it usually lives in a separate job.

## Fewer bugs

Crucible doesn't rely on discipline to keep business logic free of side effects: a rule that calls a database, reads a file or even prints a line doesn't compile.

It can also find mistakes in the rules themselves. You state what must always be true, and a test tries sequences of commands to break it. For example, if someone reworks cancellations and forgets that an order may already be paid, the test shows how a paid order can still be cancelled:

```
Order OrderId(42) breaks "a paid order is never cancelled" after 4 commands:
  1. Customer(ann): AddItem(Sku(tea),1,Money(450))
  2. Customer(ann): CheckOut
  3. Customer(ann): Pay(pay-42)
  4. Customer(ann): Cancel(changed my mind)
```

## Guardrails for AI agents

Crucible is highly constrained, so an agent has very few ways to implement a given feature: an aggregate decides whether to accept a command, a policy reacts to events, and a view keeps data for display. This leads to better code, which is also easier to review.

Suppose you ask an agent to cancel unpaid orders after 30 minutes. In most codebases, it could add a column, a scheduled job and a query that updates orders directly. With Crucible, it is one line in the checkout, and the existing rules for cancelling an order still apply. If it breaks one of them, the test above tells it what to fix.

## Less infrastructure

Without Crucible, you would need optimistic locking, an outbox, a job scheduler and a retry mechanism, which is a lot of code that is hard to get right. The runtime of Crucible includes all of it, so if a server crashes just after a checkout, another one picks up the work.

It runs inside your application, without a message broker or a workflow engine, and keeps its data in the store of your choice. Postgres is supported out of the box, and you can write a store for another database. In tests, everything runs in memory and you control the clock.

## When to use Crucible

Crucible is a good fit for applications with rich business rules (orders, payments, bookings, inventory). It also helps when a process depends on deadlines or calls several external services, because it tries again when a call fails and continues after a crash. If your application mostly reads and writes records, there is less to gain.

There are two trade-offs to be aware of:

- **Reads**: you read an aggregate by its id, or a view that you defined by its key. There are no queries with filters or joins.
- **Transactions**: a command changes a single aggregate. A transfer between two accounts takes several steps.
