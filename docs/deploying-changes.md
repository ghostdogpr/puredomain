# Deploying changes

A new version of the application starts with orders, reservations and unfinished work from earlier versions. It needs to find that data, read it and apply the right rules to it. During a rolling deployment, the old version may also need to read what the new one writes.

## Names and keys

PureDomain uses the names of aggregates, state machines, views and policies in the store. Renaming `Inventory` to `Stock` leaves the product histories under `Inventory`. A request to `Stock` can then see an empty warehouse.

`Aggregate` and `StateMachine` store the latest state. `EventSourced` stores the history and the latest [snapshot](./aggregates.md#snapshots) under separate keys. Switching between these storage formats requires migrating existing instances.

Names also identify unfinished work. A runtime that only knows a renamed `Fulfillment` won't pick up pending payments or list dead letters under its old name. Renaming `Order` leaves scheduled cancellations and the [saved outcomes of commands sent with an id](./runtime.md#retrying-a-request) behind. Account for outstanding work before renaming or removing a component.

Within an aggregate or view, the runtime looks up an instance id or view key by its **exact JSON text**. Adding a field to `Sku` can change the key for tea, even if the field is optional and the new code can decode old values.

Equal keys must produce identical text. The derived codecs can't guarantee that for `Set`, `Map`, `BigDecimal`, `Double` or `Float`. For example, two equal sets can list their elements in different orders. If an id or key contains one of these types, give it a stable encoding and test it.

If you [rename the Postgres table](./runtime.md#choosing-the-table-name), plan for downtime so all servers switch together.

## Testing stored values

You can put compatibility tests in `domain/src/test/scala` with the testkit. If the application supplies [custom codecs](./runtime.md#opening-and-closing-a-runtime), run the tests in `app` with those codecs in scope. If you use MUnit there, add the same test dependency as in [`domain`](./project-setup.md#an-sbt-build).

Keep examples of the JSON written by the released application. Test that the next version can read them and that the values still mean the same thing. For ids and keys, also check what the new version writes.

For example, the shop keeps the history of `Inventory`. This test checks both the key that finds the history and a sale in it.

```scala ignore
import puredomain.runtime.Json
import shop.*

val sku = summon[Json[Sku]]
assert(sku.encode(Sku("tea")) == """{"value":"tea"}""")

val events = summon[Json[Inventory.Event]]
val sale = """{"Sold":{"order":{"value":"42"},"quantity":3}}"""
assert(events.decode(sale) == Inventory.Event.Sold(OrderId("42"), 3))
```

Renaming `quantity` to `boxes` in Scala would leave the old event with a field called `quantity`. Keep that name in the stored format or teach the new codec to read the old form. A test that only encodes and decodes a new sale would miss the change.

## What can survive a release?

Look beyond the types the application reads on startup. A customer might retry a request next week, or a scheduled cancellation might be the first use of an old command.

| What the store keeps | What to check before a release |
| --- | --- |
| Current state of an `Aggregate` or `StateMachine` | Load an existing instance and send its next command. Changing `initial` affects instances with no saved state. |
| History and snapshot of an `EventSourced` aggregate | The runtime keeps using an old snapshot if it can decode it as the new `State`. Check that applying later events to that snapshot gives the same state as replaying the full history from `initial`. |
| A [command sent with an id](./runtime.md#retrying-a-request) | Retry both an accepted request and a rejected one. The runtime looks up the saved rejection by type name, so removing or renaming that type breaks the retry. |
| A view's values | Check that you can still read existing values or [rebuild the view](./events-and-views.md#adding-or-changing-a-view). Each source needs a history or a `fill`. |
| A [deadline](./time-and-deadlines.md#when-the-deadline-arrives) | The stored command and context must still decode. The rules in the version that runs the command decide what happens. |
| A policy waiting to retry, or a [dead letter](./policies.md#dead-letters) | Check that the policy can still handle the old event. Keep [keys for capability calls](./policies.md#keeping-keys-stable) stable. For each instance or transaction, repeat earlier commands in the same order with their original contexts. If a command or context still differs on replay, the runtime refuses the send again. |

Changing `initial` leaves an existing snapshot untouched. A fix to `evolve` applies only to events after the snapshot. For example, suppose you add `sold: Int = 0` to `Inventory.State` and count sales in `evolve`. Even if the shop sold three boxes of tea before the snapshot, `sold` starts at zero when the runtime reads it.

There's no setting to force a full replay. If the runtime can't decode the snapshot, it replays the whole history from `initial` with the new code.

## Rolling out a change

::: warning Old servers can silently drop new fields
Suppose the shop adds an optional gift message to an order. With the default codecs, an old server can read the order and ignore the new field. When it records payment, it writes back the whole state without the message.
:::

Plan the rollout so that every server can **read and preserve** the new data before you start using it.

1. Deploy a version that understands both stored forms. For the gift message, let existing orders default to no message and preserve any message when updating the order. Keep the option to add one disabled.
2. Once every server runs that version, let customers add messages. Do the same before writing a new state, command, event or rejection. An older server that encounters an unknown case can throw `CodecFailure`.
3. If you need to roll back, return to the version from step 1. Turning off new writes still leaves messages in orders, events in histories and commands waiting to run.

Test this in both directions. Have the new version load an old order. Then have the oldest version you plan to run alongside it update a new order, and check that the message survives.

## Background work during a rollout

When you add a view or raise its version, [stop the old servers within an hour](./events-and-views.md#while-the-view-is-being-built). Wait until the new version can answer reads before directing those requests to it.

For sources without a history, old servers running this version of PureDomain pass events to the new view during that hour, even if their model doesn't include it. For event-sourced aggregates, the new view can catch up from the history.

If you add a case to an existing view without raising its version, the new case can miss events from old servers. Both versions of the application share the view's values, so they must preserve each other's data and agree on how to update it.

For policies, both the server that accepts the command and the one that handles the event matter.

- **Adding a policy.** If you add a policy that responds to `Sold`, sales handled by servers without that policy never reach it. If every sale must count, pause those writes during the change or arrange to process the missing sales separately.
- **Changing a policy.** Servers running different versions of the same policy can handle or retry each other's events. If you add a case for an existing event, an old server can take it, find no matching case and mark it handled. An old server that accepts a command also gives the policy no work for an event that only the new case handles. Make sure both versions can handle the work that arrives while they overlap.
- **Moving a case to another policy.** If you move `Returned` from `Fulfillment` to [a separate refund policy](./policies.md#when-a-policy-gives-up), old and new servers could both issue a refund or both skip it. Pause returns, let pending refunds finish and resolve any dead letters for returns. Replace every server before accepting returns again.
- **Disabling retries.** Switching to `Retries.none` can give an event that's already retrying one more attempt. Let pending work finish before switching.
