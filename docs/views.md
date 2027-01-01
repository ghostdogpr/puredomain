# Views

A **view** maintains a value for each key by processing [events](./aggregates.md#emitting-events). Use one to combine information from several instances or keep track of past events.

In the [shop](https://github.com/ghostdogpr/puredomain/tree/main/examples/shop/domain/src/main/scala/shop), the [query](./aggregates.md#queries) `Inventory.stock(tea)` tells you how much tea is available. How many boxes has the shop sold? `Inventory` removes each reservation after the sale, so the `Sales` view counts boxes as they sell.

## Defining a view

In `View[K, V]`, `K` is the key the caller will look up and `V` is the answer for that key. `Sales` keeps one pair of counts per product. Each product starts with the same `initial` value.

```scala
object Sales extends View[Sku, Sales.Item] {
  final case class Item(reserved: Int, sold: Int) {
    def reserve(quantity: Int): Item =
      copy(reserved = reserved + quantity)
    def release(quantity: Int): Item =
      copy(reserved = reserved - quantity)
    def sell(quantity: Int): Item    =
      Item(reserved - quantity, sold + quantity)
  }

  def initial = Item(0, 0)

  val on = from(Inventory) {
    case (sku, Inventory.Event.Reserved(_, quantity)) =>
      update(sku)(_.reserve(quantity))
    case (sku, Inventory.Event.Released(_, quantity)) =>
      update(sku)(_.release(quantity))
    case (sku, Inventory.Event.Sold(_, quantity))     =>
      update(sku)(_.sell(quantity))
  }
}
```

Each case in `from(Inventory)` matches a pair, `(sku, event)`. `update(sku)(_.sell(quantity))` calls `sell` on the current counts for that product and stores the result. The view ignores the order id because it totals quantities across all orders.

Use `update(key)(change)` to compute a new value from the previous one, or `set(key)(value)` to replace it, as the [`Orders` view](#listing-the-keys-of-a-view) does with an order's status.

The view can read the [event id](#keeping-a-log) and [time](#choosing-keys-and-sources), but it has no access to the inventory's state or the caller's context. That's why `Sold` carries the quantity even though the `Sell` command only needs the order id.

When the shop sells three boxes of tea, the view moves them from one count to the other.

| Event for `tea` | Reserved | Sold |
| --- | ---: | ---: |
| `Restocked(20)` | 0 | 0 |
| `Reserved(order, 3)` | 3 | 0 |
| `Sold(order, 3)` | 0 | 3 |

`Sales` ignores `Restocked` because no case matches it. If the order is cancelled instead of paid, `Released(order, 3)` brings both counts back to zero.

## Reading a view

Register the view in the [model](./project-setup.md#where-to-declare-the-model). Include every source aggregate in the first argument list and the view in the second.

Call `shop.read(Sales(tea))` with `tea` set to `Sku("tea")`. The call takes no context. It returns `Sales.Item(reserved = 0, sold = 3)` once the view processes the sale. For an unknown key it returns `initial`.

The runtime updates views in the background. Choose what to read based on how current the answer needs to be.

| What you need | What to read |
| --- | --- |
| Confirmation that checkout succeeded | The receipt returned by `send`. |
| The current status of one order | A [query](./aggregates.md#queries) such as `Order.status`. |
| A list or total that can lag behind | A view such as `Orders` or `Sales`. |

For a decision that depends on stock, check it in the command that reserves it. Even a query can go stale between requests.

PureDomain saves the new counts and the view's progress together. If the runtime crashes and retries an update, the same sale still counts only once.

In a [test](./test-runtime.md#following-a-command-through-the-model), you can assert the counts immediately after `send`.

## Choosing keys and sources

Choose a key for each value the caller needs. For example, to count sales of one product in one month, use the pair `(Sku, YearMonth)`.

```scala ignore
import java.time.{YearMonth, ZoneOffset}

object MonthlySales extends View[(Sku, YearMonth), Int] {
  def initial = 0

  val on = from(Inventory) {
    case (sku, Inventory.Event.Sold(_, quantity)) =>
      val month = YearMonth.from(time.atZone(ZoneOffset.UTC))
      update((sku, month))(_ + quantity)
  }
}
```

Inside a `from` case, `time` is the `Instant` the command read as `now` when it emitted the event. A sale at 23:59 UTC on 31 January counts towards January even if the view processes it in February.

One case can call `update` several times. For example, a view of orders by product could handle `Order.Event.Paid` and update one key for each product in the order.

A view can listen to several aggregates by combining `from` blocks with `orElse`, as in `from(Order) { ... } orElse from(Delivery) { ... }`. Only the first matching case handles each event. If no case matches, the view ignores it.

PureDomain preserves the order of events from one instance. Events from different instances can arrive in either order, even when they update the same key. Adding quantities gives the same total either way. Keeping the last value to arrive can give different answers each time the view is rebuilt.

## Listing the keys of a view

Call `shop.read(Sales.newest(50))` to get up to 50 products and their counts. `newest` and `oldest` sort products by the first event that changed their counts. Later sales leave the order unchanged. For other sort orders, [use SQL with your own table](./stores.md#using-your-own-tables).

To list one customer's orders, use a pair as the key and put the customer first. Each order event carries the customer because the instance id gives the view only the order id.

When you add the view, the shop may already have orders. Each `Order` keeps only its current state, so there's no event history to replay. Use [`fill`](#adding-or-changing-a-view) to populate the view once from existing orders. Here, `fromState(Order)` selects orders that customers have already checked out. The `on` handler processes subsequent events.

```scala
object Orders extends View[(Customer, OrderId), Order.Status] {
  def initial = Order.Status.Open

  override val fill = fromState(Order) {
    case (order, Order.State(Some(customer), _, status)) if status != Order.Status.Open =>
      set((customer, order))(status)
  }

  val on = from(Order) {
    case (order, Order.Event.Placed(customer, _, _))         =>
      set((customer, order))(Order.Status.Placed)
    case (order, Order.Event.Paid(customer, _, payment))     =>
      set((customer, order))(Order.Status.Paid(payment))
    case (order, Order.Event.Cancelled(customer, _, reason)) =>
      set((customer, order))(Order.Status.Cancelled(reason))
  }
}
```

`of(ann)` selects only Ann's orders. With `val page = shop.read(Orders.of(ann).newest(10))`, `page.values` holds up to ten `(OrderId, Order.Status)` pairs, newest first. An order added by `Placed` sorts by checkout time. For keys added by `fill`, PureDomain uses the time it first saved the instance. For Ann's order, that's when she added the first item.

If `page.next` is `None`, you're on the last page. Otherwise, read the next one with `shop.read(Orders.of(ann).newest(10, after = page.next))`. Pages are live, so you may see changes made between reads.

## Keeping a log

Since `Restocked` has no delivery id, use `eventId` to give each delivery its own line, even when two arrive at the same time.

```scala ignore
object Restocks extends View[(Sku, EventId), Int] {
  def initial = 0

  val on = from(Inventory) {
    case (sku, Inventory.Event.Restocked(quantity)) =>
      set((sku, eventId))(quantity)
  }
}
```

`shop.read(Restocks.of(tea).oldest(20))` gives you the first 20 deliveries of tea as `(event, quantity)` pairs, with the time in `event.time`.

## Adding or changing a view

How you populate a view depends on what each source stores.

| Source | How existing data reaches the view |
| --- | --- |
| [`EventSourced`](./event-sourcing.md) | PureDomain replays the history. A new `Sales` view counts earlier sales. |
| `Aggregate` or `StateMachine` | Define `fill` to read current states. The [`Orders` view](#listing-the-keys-of-a-view) lists orders already checked out and skips open orders. |

`fromState` receives the instance id and current state. For example, an order's state shows whether Ann paid, but has no payment timestamp. The compiler rejects `eventId` and `time` inside `fromState`.

### When to define `fill`

For a new view, every source without a history that already has instances needs a `fill`. Otherwise the runtime won't start. Combine several `fromState` blocks with `orElse`. To count only future events, explicitly skip existing orders.

```scala ignore
override val fill = fromState(Order) { case _ => () }
```

### Rebuilding a view

When you change what a view stores or computes, raise its `version`. For the first change, add `override val version = 2`. Every source without a history now needs a `fill`, even if it has no instances yet.

Each runtime updates only its own version. If you restore an earlier definition, give it a new, higher version.

### While the view is being built

When you add a view or raise its version, PureDomain makes a first pass over the instances of each source. Until that pass finishes, `Runtime.read` for that view throws `RebuildInProgress`. Commands, queries and other views can continue.

::: warning Stop old servers within an hour
You can read the view before it has caught up with [writes from old servers](./deploying-changes.md#background-work-during-a-rollout). One hour after the rebuild starts, PureDomain checks the instances again for anything it missed. The view can miss events that old servers write after this second pass.
:::
