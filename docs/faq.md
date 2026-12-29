# FAQ

## Which platforms does PureDomain support?

Use Scala 3.9 or later. The runtime and testkit need JDK 21 or later. You can also share your [domain module](./project-setup.md) with Scala.js and Scala Native through `puredomain-core`.

## Do I need ZIO or Ox?

No. The [direct runtime](./runtime.md#sending-a-command) works with plain Scala on virtual threads. You can also use [Ox](./runtime.md#ox) or run the same model with [ZIO](./runtime.md#zio).

## Can I use my existing Postgres tables?

Yes. An aggregate or state machine can [start from existing rows](./postgres.md#starting-from-existing-rows). PureDomain must then be the only writer. A view needs an empty table. Writes you make separately to other tables commit independently of the command.

## Do I need event sourcing to use a view?

No. A regular `Aggregate` can emit events and [fill a new view](./events-and-views.md#adding-or-changing-a-view) from current state. Choose [event sourcing](./event-sourcing.md) if you'll need to replay past events, for example to count sales by month when the state has no sale dates.

## Can I change two aggregates together?

Yes. Use a [transaction](./transactions.md) to change several instances together, even across aggregates. Use a [policy](./policies.md) for work that can wait or needs an external service.

## Does `send` wait for policies and views?

In an application, `send` waits for the command's changes to be saved. Policies and views run in the background. Right after checkout, a [query](./aggregates.md#queries) sees the order, but the customer's list of orders may still be catching up.

In tests, [`TestRuntime.send`](./testing.md#following-a-command-through-the-model) finishes all work due now before returning.

## Does a command id prevent duplicate payments?

A [command id](./runtime.md#retrying-a-request) lets the client retry checkout without placing the order again while the store keeps its outcome. The [payment policy](./policies.md#retries) can still call the bank twice if the bank charges the card and its reply gets lost.

In the payment implementation, pass the `key` field of the [`CallKey`](./policies.md#keeping-keys-stable) to the bank as an idempotency key. The bank or your payment implementation must recognise that key and return the original payment id. If neither can, [limit the policy to one attempt](./policies.md#when-a-policy-gives-up) and flag uncertain payments for review.

## What is the difference between PureDomain and PureLogic?

[PureLogic](https://ghostdogpr.github.io/purelogic/) provides operations such as `ensure` and `update` for pure business logic in direct style. PureDomain builds on those operations to [model a business](./why-puredomain.md), test its rules and run it with persistent storage.
