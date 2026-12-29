# Events and views

An **event** records something that happened when an aggregate accepted a command. A **view** uses events to maintain a value for each key.

Use a [query](./aggregates.md#queries) when one instance already has the answer in its current state. Use a view when the answer depends on past events or combines information from several instances.

In the [example shop](https://github.com/ghostdogpr/puredomain/tree/main/examples/shop/domain/src/main/scala/shop), the query `Inventory.stock(tea)` tells you how much tea is available. The shop reserves tea at checkout and removes the reservation when the customer pays. `Inventory` keeps no running total of sales. The `Sales` view does.

## What belongs in an event?

When handling an event, a view receives the instance id and the event. It can also read the [event id](#keeping-a-log) and the time the event was emitted. It can't read the aggregate's state or the command's context, so include any other facts it needs in the event.

For example, the shop sends `Sell(order)` to the inventory instance for tea. The command needs only the order id because `Inventory` knows how many boxes it reserved. The `Sold` event also carries the quantity so `Sales` can count them.

```scala
enum Event {
  case Restocked(quantity: Int)
  case Reserved(order: OrderId, quantity: Int)
  case Released(order: OrderId, quantity: Int)
  case Sold(order: OrderId, quantity: Int)
}
```

The `Sell` case in `handle` looks up the quantity before [`evolve`](./aggregates.md#choosing-between-aggregate-and-eventsourced) removes the reservation.

```scala
case Command.Sell(order)              =>
  state.reservations.get(order).foreach { quantity =>
    emit(Event.Sold(order, quantity))
  }
```

The product code (`Sku`) is the instance id, so `Sold` doesn't have to repeat it.

Keep personal data out of events. For example, store a customer's email address in a separate profile aggregate and refer to the customer by id in payment events. You can then [delete the profile](./runtime.md#deleting-an-instance) and still keep the amounts in the payment history.

A command can emit any number of events. Here `Sell` succeeds without emitting anything if there's no reservation. If a command is rejected, PureDomain discards all the events it emitted.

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

Each case in `from(Inventory)` matches a pair, `(sku, event)`. `update(sku)` applies a function to the current value for that key. The view ignores the order id because it totals quantities across all orders.

When the shop sells three boxes of tea, the view moves them from one count to the other.

| Event for `tea` | Reserved | Sold |
| --- | ---: | ---: |
| `Restocked(20)` | 0 | 0 |
| `Reserved(order, 3)` | 3 | 0 |
| `Sold(order, 3)` | 0 | 3 |

`Sales` ignores `Restocked` because no case matches it. If the order is cancelled instead of paid, `Released(order, 3)` brings both counts back to zero.

## Reading a view

Register the view in the second argument list of `Model`, alongside any policies. The first list must include every aggregate the view reads. Here `Sales` reads `Inventory`, and `Orders` reads `Order`. `Fulfillment` is the policy that sends `Sell` when an order is paid.

```scala
val Shop = Model(Inventory, Order, Delivery)(Sales, Orders, Fulfillment)
```

Call `shop.read(Sales(tea))` on the runtime with `tea` set to `Sku("tea")`. `read` takes no context and returns the value directly. For tea, that's `Sales.Item(reserved = 0, sold = 3)` once the view processes the sale. For a key with no stored value, it's `initial`.

The runtime updates views in the background, so use them for lists and totals that can be a moment behind. Right after a command, show the reply that `send` returns or ask a [query](./aggregates.md#queries), which sees every command that has already returned. After checkout, for example, show the customer the receipt or the result of `Order.status`. Keep decisions that need current information in the aggregate. `Inventory` checks the stock in the same command that reserves it.

PureDomain saves the new counts and the view's progress together. If the runtime crashes and retries an update, the same sale still counts only once.

In a [test](./testing.md#following-a-command-through-the-model), you can assert the counts immediately after `send`.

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

You can list the keys of any view with their values, as in `shop.read(Sales.newest(50))`. Both `newest` and `oldest` sort keys by the time of the first event that changed each one. For keys that [`fill`](#adding-or-changing-a-view) adds from an instance's state, they use the time the instance was first saved. To sort by name or quantity sold, [keep the view in your own Postgres table](./runtime.md#using-your-own-tables) and use SQL.

To list one customer's orders, use a pair as the key and put the customer first. The instance id gives the view only the order id, so every event must carry the customer, even `Cancelled`.

```scala
object Orders extends View[(Customer, OrderId), Order.Status] {
  def initial = Order.Status.Open

  override val fill = fromState(Order) {
    case (order, Order.State(Some(customer), _, status)) if status != Order.Status.Open =>
      update((customer, order))(_ => status)
  }

  val on = from(Order) {
    case (order, Order.Event.Placed(customer, _, _))         =>
      update((customer, order))(_ => Order.Status.Placed)
    case (order, Order.Event.Paid(customer, _, payment))     =>
      update((customer, order))(_ => Order.Status.Paid(payment))
    case (order, Order.Event.Cancelled(customer, _, reason)) =>
      update((customer, order))(_ => Order.Status.Cancelled(reason))
  }
}
```

`of(ann)` selects only Ann's orders. With `val page = shop.read(Orders.of(ann).newest(10))`, `page.values` holds up to ten `(OrderId, Order.Status)` pairs, newest first. An order added by `Placed` sorts by checkout time. One added by `fill` sorts by when Ann first added an item. Paying an order doesn't move it.

If `page.next` is `None`, you're on the last page. Otherwise, read the next one with `shop.read(Orders.of(ann).newest(10, after = page.next))`. Pages are live, so you may see changes made between reads.

## Keeping a log

Since `Restocked` has no delivery id, use `eventId` to give each delivery its own line, even when two arrive at the same time.

```scala ignore
object Restocks extends View[(Sku, EventId), Int] {
  def initial = 0

  val on = from(Inventory) {
    case (sku, Inventory.Event.Restocked(quantity)) =>
      update((sku, eventId))(_ => quantity)
  }
}
```

`shop.read(Restocks.of(tea).oldest(20))` gives you the first 20 deliveries of tea as `(event, quantity)` pairs, with the time in `event.time`.

## Adding or changing a view

Each source determines how far back a new view can look.

- An [`EventSourced` aggregate](./aggregates.md#choosing-between-aggregate-and-eventsourced) keeps its history. When you add `Sales`, PureDomain fills it from the history of `Inventory`, so earlier sales count too.
- An `Aggregate` or a `StateMachine` keeps only its current state. The [`Orders` view](#listing-the-keys-of-a-view) uses `fill` to list the current status of orders already checked out. It skips open orders.

For each existing order, `fromState(Order)` receives the order id and state once. Later events go through `on`. A new order uses only `on`. The state tells you whether Ann paid, but it doesn't identify the payment event or say when it happened. The compiler rejects `eventId` and `time` inside `fromState`.

If a source without a history already has instances, a new view must define a `fill` for it or the runtime won't start. To use only future events, write `override val fill = fromState(Order) { case _ => () }`. If `on` reads several such sources, combine their `fromState` blocks with `orElse` in `fill`.

If you change what a view stores or computes, raise its `version` to rebuild it. For the first change, add `override val version = 2`. Every source without a history then needs a `fill`, even if it has no instances yet.

Each runtime updates only the version it runs. If you restore an earlier definition, give it a new, higher version.

### While the view is being built

When you add a view or raise its version, PureDomain makes a first pass over the instances of each source. Until that pass finishes, `Runtime.read` for that view throws `RebuildInProgress`. Commands, queries and other views can continue.

::: warning Stop old servers within an hour
You can read the view before it has caught up with [writes from old servers](./deploying-changes.md#background-work-during-a-rollout). One hour after the rebuild starts, PureDomain checks the instances again for anything it missed. The view can miss events that old servers write after this second pass.
:::
