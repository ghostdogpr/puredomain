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

[`TestRuntime`](./testing.md#checking-invariants) checks the commands you send in a test. To have the testkit choose the commands and their order, call `check` on an aggregate or a model. Here's how the [shop's test](https://github.com/ghostdogpr/crucible/blob/main/examples/domain/src/test/scala/shop/ShopRules.scala) checks the whole model.

```scala ignore
import crucible.testkit.*

Shop.check()
```

The shop accepts at most 10,000 boxes in one restock. How does `check` know to try that many? It varies the quantity to find where the shop starts rejecting deliveries. It tries both `Restock(10000)` and `Restock(10001)` without you having to supply either quantity.

`check` explores one instance of each aggregate independently, using the first sample of its id type. Policies, views and deadlines don't run. The clock stays at `1970-01-01T00:00:00Z`, so a delivery can never become too old to return. Use [a test with `advance`](./time-and-deadlines.md#advancing-time-in-tests) for rules that depend on time passing.

### How the search works

Starting from the initial state, `check` tries sample commands with sample contexts. It repeats this for each new state it reaches. A rejection leaves the state unchanged. Only accepted commands and their events count for `onCommand` and `onEvent`. An `onState` rule can fail even in the initial state.

Consider `AddItem(sku, quantity, price)`. Trying every combination at each step can exhaust the state limit before the order reaches checkout. To make room for longer sequences, `check` runs up to three searches from the initial state. Each uses up to 64 combinations per case class.

1. The first search aims to use each sample of each field at least once.
2. The second aims to cover every pair of samples from different fields. It can catch a bug that only occurs at a particular quantity and price.
3. The last tries all combinations of product, quantity and price, up to the same limit.

Each search tries shorter sequences first. As soon as one finds a violation, `check` stops exploring that aggregate and fails the test. The [failure report](./modelling.md#can-we-overbook-a-lesson) names the rule and shows the shortest sequence that broke it in that search. A later search might have found a shorter one. `check` also reports commands and invariants that throw.

## Reading the result

`check` prints a summary for each aggregate. Here's what the shop prints for `Inventory`.

```text
Inventory Sku(a): reached 75040 states with the supplied samples within 20 commands.
  Warning: the limit of 100000 states stopped it early, so it may have missed a broken rule. A higher maxStates or fewer samples go further.
```

**The test passes despite the warning.** The invariants held for the states the search visited. A longer sequence or different values could still break a rule.

By default, the searches share a limit of about 100,000 states **per aggregate**. If two searches reach the same state, it counts twice towards the limit but only once in the summary. That's why you can see a warning at 75,040 states.

For a [state machine](./state-machines.md), the summary also lists any states and transitions the samples never reached. For other aggregates, it lists the commands that were never accepted, such as `Never accepted: Redeem.` The rules of these commands weren't tested, so give samples that they accept.

To go further, raise `maxStates` or narrow the samples. Raising the limit costs time and memory.

## Choosing samples

The testkit provides samples for `Unit`, `Boolean`, `Int`, `Long`, `BigInt`, `BigDecimal`, `String`, `UUID`, `Duration`, `Instant` and `LocalDate`. For `Instant` it tries the fixed time of the search, a minute later and a minute earlier. For `LocalDate` it tries the date of the search, the next day and the previous day.

For `Option`, `List`, `Vector`, `Seq`, `Set` and `Map`, it tries the empty case and each sample element on its own. It derives samples for enums, sealed traits and case classes from their cases and fields. For example, the shop gets samples for `Money` because it wraps a `BigInt`.

`Sample.of[A].values` shows the starting samples. For example, `Sample.of[Int].values` gives `List(0, 1, 2, -1)`. For `Int`, `Long`, `BigInt` and `BigDecimal` in commands, the search also tries both sides of the limits it finds. For `BigDecimal`, these are whole numbers. To catch overflows it tries the smallest and largest `Int` and `Long` values. For `BigInt` and `BigDecimal`, it tries values just outside the range of a `Long`.

::: warning Check sizes before allocating memory
If a command builds a list of `n` items, reject excessive values of `n` before building the list. Otherwise a single command can take minutes to fail with an `OutOfMemoryError`. Lowering `maxStates` won't limit the size of `n`.
:::

Supply a `given Sample` if the testkit can't derive samples for a type or you want to focus on particular values. For example, you can limit the search to one product, one order and batches of 10,000 boxes.

```scala ignore
given Sample[Sku] = Sample(Sku("tea"))
given Sample[OrderId] = Sample(OrderId("42"))
given Sample[Int] = Sample(10_000)

Inventory.check()
```

A `given` **replaces** the samples of its type everywhere in the search. Both `Restock` and `Reserve` now use only 10,000. The testkit won't try nearby quantities or extreme values, so this test would miss a bug that allows reservations of zero boxes.

## Requiring a complete search

With these samples, the search finishes after reaching 66 states. To make the test fail if the search ever stops early, use `explore` with the same samples in scope.

```scala ignore
val result = Inventory.explore(maxStates = 100)
assert(result.isComplete, result.failure.getOrElse(result.summary))
```

`explore` runs the same searches as `check` without printing or failing the test. It returns an `Exploration` for one aggregate or a list of results for a model. `isComplete` is true only if every search ran out of new states. Read `failure` for the report and `cause` for any exception that led to it.
