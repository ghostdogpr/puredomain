# Invariants

An **invariant** is a condition that must hold for every sequence of commands. For example, available stock must never go below zero, even if the shop adds a new way to reserve it.

Declare invariants on the aggregate. Crucible checks them **only in tests**. In the application, [the rules in `handle`](./aggregates.md#reusable-rules) must reject invalid commands.

## Choosing what to check

Use `onState` when you can tell whether a state is valid just by looking at it. Use `onCommand` when you need to compare what changed. Use `onEvent` when you care about the facts the aggregate reported.

Here's how you could use all three in the shop's [`Inventory`](https://github.com/ghostdogpr/crucible/blob/main/examples/domain/src/main/scala/shop/Inventory.scala). Each instance tracks one product. Its `total` counts both available stock and boxes set aside for orders.

```scala ignore
override val invariants = List(
  onState("the stock is never negative")(_.stock >= 0),
  onState("the stock fits in the warehouse")(_.total <= MaxTotal),
  onState("every reservation is positive") {
    _.reservations.values.forall(_ > 0)
  },

  onCommand("reserving or releasing keeps the total") {
    case Command.Reserve(_, _) | Command.Release(_) =>
      after.total == before.total
  },

  onEvent("a sale reports the quantity reserved") {
    case Event.Sold(order, quantity) =>
      before.reservations.get(order).contains(quantity)
  }
)
```

Suppose the shop reserved three boxes of tea for an order. `Sell` removes the reservation. If the `Sold` event says two boxes, the inventory still looks right, but the [sales view](./events-and-views.md#defining-a-view) counts only two. The event invariant catches the mistake.

Each rule applies only to the cases it matches. If `Sell` emits nothing, `onEvent` has nothing to check. To require an event, check `events` in `onCommand`.

Both `onCommand` and `onEvent` can read `id`, `context`, `now` and all the `events` in order. Even if a command emits several events, `before` and `after` describe the state on either side of the **whole command**.

## Searching for a violation

[`TestRuntime`](./testing.md#checking-invariants) checks the commands you send in a test. To have the testkit choose the sequence, import `crucible.testkit.*` and call `Inventory.check()` in a test.

`check` starts with the initial state and tries every sample command with every sample context. It repeats this for each new state it reaches, trying shorter sequences first. A rejection leaves the state unchanged. Only accepted commands and their events count for `onCommand` and `onEvent`.

If an invariant returns `false` or throws, `check` fails the test with the rule's name and [the shortest sequence it found](./modelling.md#can-we-overbook-a-lesson). It also reports commands that throw. An `onState` rule can fail before the first command if the initial state is already invalid.

Calling `check` on a model explores one instance of each aggregate independently, using the first sample of its id type. Policies, views and deadlines don't run. The clock stays at `1970-01-01T00:00:00Z`, so a delivery can never become too old to return. Use [a test with `advance`](./time-and-deadlines.md#advancing-time-in-tests) for rules that depend on time passing.

## Choosing samples

The testkit provides samples for `Unit`, `Boolean`, `Int`, `Long`, `String` and `Duration`. For `Option` and `List`, it tries the empty case and each sample element on its own.

For enums, sealed traits and case classes, the testkit derives samples from their cases and fields, keeping up to 64 combinations per case class.

::: tip Inspecting the samples
Use `Sample.of[A].values` to see the samples for a type. For example, `Sample.of[Inventory.AnyCommand].values` shows the commands the search will try with the givens in scope.
:::

If the testkit can't derive samples, supply them in the test. For example, `Money` wraps a `BigInt`, which has no default samples. To run `Shop.check()`, the [shop tests](https://github.com/ghostdogpr/crucible/blob/main/examples/domain/src/test/scala/shop/ShopRules.scala) define `given Sample[Money] = Sample(Money(450), Money(1200))`.

The shop's limit (`MaxTotal`) is 100,000 boxes per product, including reservations. With the default `Int` samples of 0, 1, 2 and -1, it takes at least 50,000 restocks to get there. To test that limit, use the largest restock the shop accepts, 10,000 boxes.

```scala ignore
import crucible.testkit.*

given Sample[Sku] = Sample(Sku("tea"))
given Sample[OrderId] = Sample(OrderId("42"))
given Sample[Int] = Sample(10_000)

Inventory.check()
```

A `given` **replaces** the samples of its type everywhere in this search. Both `Restock` and `Reserve` now use 10,000. The search can reach 100,000 boxes in ten commands, but it would miss a bug that allows reservations of zero boxes. The shop tests use `Sample(0, 1, 100, 10_000, -1)` to cover small orders and invalid quantities too.

## Reading the result

`check` prints a summary for each aggregate. Here's the result with `Sample(10_000)`.

```text
Inventory Sku(tea): reached 66 states with the supplied samples. No new states after 20 commands.
```

With one order and quantities of 10,000, there are eleven possible stock levels with no reservation, ten with 10,000 boxes reserved, and so on down to one with all 100,000 reserved. Reaching that last state takes ten restocks and ten reservations.

A completed search covers every state reachable with those samples. For a [state machine](./state-machines.md), the summary also lists any states and transitions the samples never reached.

By default, the testkit explores up to about two million states **per aggregate**. Set `maxStates` to change that limit. Raising the limit costs time and memory. Fewer samples can let the search go further within the same limit.

::: warning A passing check can be incomplete
If the search stops at `maxStates`, `check` prints a warning and the test still passes. A longer sequence could still break a rule.
:::

`explore` runs the same search and returns the result without printing it or failing the test. With the same samples in scope, you can require the search to finish.

```scala ignore
val result = Inventory.explore(maxStates = 100)
assert(result.isComplete, result.failure.getOrElse(result.summary))
```

`explore` returns an `Exploration` for one aggregate or a list of results for a model. `isComplete` is false both when the search hits the limit and when it finds a failure. Read `failure` for the report and `cause` for any exception that led to it.
