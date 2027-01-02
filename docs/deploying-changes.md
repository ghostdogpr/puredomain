# Deploying changes

A release must read existing data and finish pending work. During a rolling deployment, old servers also need to read and preserve what new servers write.

## Names and keys

PureDomain uses each object's name to find its data and unfinished work. If you rename an object in Scala, set `storageName` to the name it already uses in the store.

For example, the shop can rename `Inventory` to `Stock` and keep the history and snapshots of every product.

```scala ignore
object Stock extends EventSourced[Sku, Unit] {
  override val storageName = "Inventory"

  // Keep the existing state, commands, events and rules.
}
```

Use `Stock` in the model and wherever you referred to `Inventory`. Keep the override in future releases. Without it, the runtime looks under `Stock` and finds no history.

The same override works for all aggregates, transactions, views and policies. It keeps scheduled commands, [saved outcomes](./runtime.md#retrying-a-request), view entries, pending policy calls and dead letters accessible. Each storage name must be nonblank and unique within the model.

Plan a migration before changing storage formats. `Aggregate` and `StateMachine` store the latest state. `EventSourced` stores the history and the latest [snapshot](./event-sourcing.md#snapshots) under separate keys.

The runtime looks up instance ids, `queryAllBy` keys and view keys by their **exact JSON text**. Adding a field to `Sku` can change the key for tea, even if the field is optional and the new code can decode old values.

Equal keys must produce identical text. The derived codecs can't guarantee that for `Set`, `Map`, `BigDecimal`, `Double` or `Float`. For example, two equal sets can list their elements in different orders. If an id or key contains one of these types, give it a stable encoding and test it.

If you [rename the store's table](./stores.md#choosing-the-table-name), plan for downtime so all servers switch together.

## Testing stored values

Save JSON examples from the released application. Test that the next version reads them correctly and writes identical keys. This test checks the key for tea and a sale in its history.

Put these tests in `domain/src/test/scala`. If the application supplies [custom codecs](./runtime.md#opening-and-closing-a-runtime), run them in `app` with those codecs in scope. Add the same [MUnit dependency](./project-setup.md#an-sbt-build) there.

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

Check data the application might read long after startup, including old commands waiting for a deadline.

| Stored data | What to test |
| --- | --- |
| Current state | Load an existing instance and send a command. A new `initial` applies to instances without saved state. |
| Event history and snapshot | Compare the state after loading a snapshot and later events with a full replay from `initial`. |
| [Command outcomes](./runtime.md#retrying-a-request) | Retry both accepted and rejected requests. Renaming a rejection type breaks lookup by type name. |
| View values | Read existing values or [rebuild the view](./views.md#adding-or-changing-a-view) from history or `fill`. |
| [Deadlines](./time-and-deadlines.md#when-the-deadline-arrives) | Decode the command and context. The version that runs the command decides its outcome. |
| Policy retries and [dead letters](./policies.md#dead-letters) | Handle the old event with [stable call keys](./policies.md#keeping-keys-stable). Repeat commands in the same order for each instance or transaction, with their original contexts. |

### Changes to event replay

The runtime uses an old snapshot whenever it can decode it as the new `State`. Changing `initial` leaves an existing snapshot untouched. A fix to `evolve` applies only to events after the snapshot. For example, suppose you add `sold: Int = 0` to `Inventory.State` and count sales in `evolve`. Even if the shop sold three boxes of tea before the snapshot, `sold` starts at zero when the runtime reads it.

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

### Lists by key

Raise `version` when you change how [`queryAllBy`](./aggregates.md#listing-instances) computes or encodes its keys. Never reuse a version. Changing only the body needs no new version.

Adding or renaming the `val` or raising its version builds the list from existing instances. Reads throw [`RebuildInProgress`](./runtime.md#handling-failures) until the first pass finishes.

Stop old servers within an hour. Their changes can take a moment to appear. An instance they were creating when the build started can be missing until the second pass an hour later.

### Views

When you add a view or raise its version, [stop the old servers within an hour](./views.md#while-the-view-is-being-built). Wait until the new version can answer reads before directing those requests to it.

For sources without a history, old servers running this version of PureDomain pass events to the new view during that hour, even if their model doesn't include it. For event-sourced aggregates, the new view can catch up from the history.

If you add a case to an existing view without raising its version, the new case can miss events from old servers. Both versions of the application share the view's values, so they must preserve each other's data and agree on how to update it.

### Policies

An old server can skip a new case when it accepts a command or when it handles the event. Servers running different versions of the same policy can also retry each other's events.

| Change | How to avoid missing or repeating work |
| --- | --- |
| Add a policy | Servers without the policy won't send it events. Pause affected writes or process missed events separately. |
| Add a case | Make sure every server can handle the event before relying on the new case. An old server can mark it handled without doing the work. |
| Move `Returned` to [a refund policy](./policies.md#services-without-idempotency-keys) | Pause returns, finish pending refunds and resolve dead letters for returns. Replace every server before resuming. |
| Switch to `Retries.none` | Let pending work finish first. An event already waiting for a retry can get one more attempt. |
