# FAQ

## What is the difference between PureDomain and PureLogic?

PureDomain is built on top of [PureLogic](https://ghostdogpr.github.io/purelogic/), a Scala library for writing pure business logic in direct style. The `ensure` and `update` methods you use in an `Aggregate` come from PureLogic.

PureDomain adds aggregates, commands, events, policies and views. Its runtime handles persistence and concurrency, and its testkit checks your rules.

## Do I need ZIO or Ox?

No. You can call the [direct runtime](./runtime.md#sending-a-command) from plain Scala on virtual threads. It also works with [Ox](./runtime.md#ox). If your application uses [ZIO](./runtime.md#zio), you can run the same model with `ZioRuntime`.

## Can I use my existing Postgres tables?

You can share a database with the rest of your application and [choose the names](./runtime.md#choosing-table-names) of PureDomain's two tables. You can also [keep an aggregate or a view in a table of your own](./runtime.md#using-your-own-tables), so that your SQL can join it with the others. An aggregate or a state machine starts from the rows that are already there, so PureDomain can take over an existing `orders` table. It must then be the only one to write its rows, and a view needs an empty table. A command and a write to your other tables commit separately.

## Do I need event sourcing to use a view?

No. A regular `Aggregate` can emit events for views and policies. You can [build or rebuild a view](./events-and-views.md#adding-or-changing-a-view) from current states, for example to list the status of each customer's orders. Choose `EventSourced` when you need to replay past events, for example to count sales by month when the state doesn't keep sale dates.

## Can I change two aggregates together?

Yes, in a [transaction](./runtime.md#sending-a-transaction). It can change instances of different aggregates or several instances of the same aggregate, such as two accounts in a transfer.

Use a [policy](./policies.md#sending-commands) when a later step can wait or needs to call another system, such as a payment provider.

## Does `send` wait for policies and views?

In an application, `send` waits for the command's changes to be saved. Policies and views run in the background. In [the shop](./shop.md), payment may still be pending when checkout returns. Even after payment, the [sales view](./events-and-views.md#reading-a-view) can take a moment to catch up.

In tests, [`TestRuntime.send`](./testing.md#following-a-command-through-the-model) finishes all work due now before returning, so you can check the sales count immediately.

## Does a command id prevent duplicate payments?

A command id alone can't prevent duplicate charges. While the store [keeps the outcome](./runtime.md#retrying-a-request), a client can retry checkout with the same command, customer, order and id. PureDomain returns the original result without placing the order again.

The runtime can also [retry the payment policy](./policies.md#retries). If the bank charged the card but its reply never arrived, the policy may call the bank again.

PureDomain supplies a `CallKey` to [capability calls](./policies.md#capabilities), which stays the same on every attempt. Pass its `key` to the bank as an idempotency key. The bank or your payment implementation must recognise that key and return the original payment id.

If the bank can't recognise repeated requests, you can [limit the policy to one attempt](./policies.md#when-a-policy-gives-up) and flag uncertain payments for review.

## Which platforms does PureDomain support?

Use Scala 3.9 or later and JDK 21 or later on the JVM. You can share your model with Scala.js and Scala Native through `puredomain-core`. The [runtime and testkit](./project-setup.md#choosing-the-application-dependencies) run on the JVM.
