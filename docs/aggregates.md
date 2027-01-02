# Aggregates

An **aggregate** owns a piece of the business's state and defines the rules for changing it. It handles commands, answers queries and can emit events or schedule commands for later.

Each instance has its own id. A command changes only the instance it addresses. Commands to the same instance take effect as if they ran one after another, even across servers sharing a store. To change several instances together, use a [transaction](./transactions.md).

## Which kind of aggregate do you need?

Start with `Aggregate` if your process has no distinct stages. Use a `StateMachine` when the allowed commands or the data you need depend on the stage.

State machine commands return `Unit` on success. You can then [query the current state](#queries), as the shop does with `Delivery.status(order)`. Use `Aggregate` if the command itself must return a value, such as the receipt from `CheckOut`.

| Type | How the state changes | Example from the shop |
| --- | --- | --- |
| `Aggregate` | A command updates the state directly. | `Order` adds an item to a basket. |
| [`EventSourced`](./event-sourcing.md) | Each change goes through an event. You can replay the full history. | `Inventory` records every sale so the shop can count past sales by product. |
| [`StateMachine`](./state-machines.md) | A transition returns the next state. | `Delivery` allows cancellation until the parcel ships. |

All three can answer queries, emit events and schedule commands. Only `EventSourced` keeps the event history. The rest of this page uses `Order` to show how to write an `Aggregate`.

## Identity and context

Declare an aggregate as an object that extends `Aggregate[I, C]`. The first type identifies the instance. The second is the **context** the application supplies with each command or query for one instance. If your aggregate needs no context, use `Unit` as its second type parameter.

```scala
final case class OrderId(value: String)

final case class Customer(name: String) extends User

object Order extends Aggregate[OrderId, Customer] {

  // Define the state, commands and rules here.
}
```

In the [shop](https://github.com/ghostdogpr/puredomain/tree/main/examples/shop/domain/src/main/scala/shop), `OrderId` identifies the order and `Customer` identifies the caller. The same customer can have several orders.

Choose the id by asking which requests must see each other's changes. Payment and cancellation compete for one order, so both use its `OrderId`. Two orders can compete for the last item in stock. That decision belongs to `Inventory`, with one instance per product code (`Sku`).

## State

The runtime saves the whole `State` of an `Aggregate` after each change. Keep only what you need to decide commands and answer queries. Define `initial` for an id the aggregate hasn't seen before.

```scala
final case class Line(quantity: Int, price: Money)

final case class State(
  customer: Option[Customer],
  items: Map[Sku, Line],
  status: Status
) {

  // Methods on State omitted.
}

def initial: State = State(None, Map.empty, Status.Open)
```

An order starts open. Adding the first item assigns the order to a customer. The order calculates the total from its items and prices.

::: tip What if the state keeps growing?
A tennis club that keeps every booking in one instance rewrites the entire list each time someone books. Split bookings by [lesson](./lesson-bookings.md#choose-the-aggregate). If you only need to know how many places remain, keep a count. If you need the full booking history, [event sourcing](./event-sourcing.md) lets you keep just the current bookings in `State` and replay past events.
:::

## Commands and replies

Declare commands in an `enum Command[+E, +A]`. Each case specifies why the command can be rejected (`E`) and what it returns on success (`A`). The compiler checks both against the implementation in `handle`.

Use a union type for multiple reasons. The shop names the combinations so it can reuse them.

```scala
type EditError     = NotYourOrder | CheckedOut
type CheckoutError = EditError | EmptyOrder
type PaymentError  = NotYourOrder | NotPlaced | AlreadyPaid
```

Here are three cases from the shop's `Command` enum.

```scala
case RemoveItem(sku: Sku)   extends Command[EditError, Unit]
case CheckOut               extends Command[CheckoutError, Receipt]
case Pay(payment: String)   extends Command[PaymentError, Unit]
```

- `RemoveItem` removes an item if the caller can edit the order.
- `CheckOut` returns a receipt. It rejects the request if the order is empty.
- `Pay` records a payment if the caller owns the order and its status is `Placed`.

Use `Nothing` for `E` if the command has no possible rejections and `Unit` for `A` if it has no value to return. The shop's `Inventory.Command.Release` has both properties. If there's no reservation to release, it leaves the stock unchanged.

## Handling a command

Define `def handle[E, A](command: Command[E, A]): Decide[E, A]` and match on the command. Each case can read four values.

| Value | Meaning |
| --- | --- |
| `state` | The current state of this instance. |
| `id` | The instance's id, of type `I`. |
| `context` | The value of type `C` supplied by the caller. |
| `now` | The [time of the decision](./time-and-deadlines.md#reading-the-clock) as a `java.time.Instant`. |

Give each change a name on `State` and keep calls to `copy` inside those methods. The checkout rule reads `update(_.checkOut)`. The `checkOut` method on `State` calls `copy(status = Status.Placed)`.

`update` applies a function to the current state. `set(newState)` replaces it. Subsequent reads of `state` see the new value. The last expression in the case gives the reply.

```scala
case Command.AddItem(sku, quantity, price) =>
  mustBeOpenToCustomer
  mustFit(sku, quantity)
  updateAndGet(_.assignTo(context).add(sku, quantity, price)).quantityOf(sku)
```

`updateAndGet(change)` applies `change` and returns the new state. `AddItem` calls `quantityOf(sku)` on that state to return the new quantity as an `Int`. If the order already contains two boxes of tea and the customer adds one, the reply is `3`.

A command can also [emit events](#emitting-events) and [schedule a command for later](./time-and-deadlines.md#scheduling-a-command).

::: info What if a check fails after an update?
PureDomain discards every change the rejected command made, including earlier updates, events and scheduled commands.
:::

## Reusable rules

Let the server decode the request and the aggregate check the values. In `AddItem`, `mustFit` requires a positive quantity and limits each product to 100 units per order. Putting the rule here protects every caller, including policies. It also lets [`check` try values such as `0` and `-1`](./getting-started.md#find-a-bug-the-example-missed) without going through the server.

| Operation | When it rejects the request |
| --- | --- |
| `ensure(condition, error)` | The condition is false. |
| `ensureNot(condition, error)` | The condition is true. |
| `fail(error)` | It always rejects. |
| `option.orFail(error)` | The option is empty. Otherwise it returns the value. |
| `either.orFail` | A `Left` supplies the rejection. A `Right` supplies the return value. |

A `Rule[E]` gives a check a name and lets you share it across commands, queries and other rules.

```scala
private def mustBeCustomer: Rule[NotYourOrder] =
  ensure(state.customer.forall(_ == context), NotYourOrder(id))

private def mustBeOpenToCustomer: Rule[EditError] = {
  mustBeCustomer
  ensureNot(state.isCheckedOut, CheckedOut(id))
}
```

`mustBeCustomer` allows an unassigned order or one that belongs to the caller. Editing an order also requires it to be open. Checking its status only needs the first rule.

Choose the helper's return type according to what it needs to do.

| Return type | What the helper can do |
| --- | --- |
| `Rule[E]` | Check a condition and reject the request with `E` if it fails. This is shorthand for `Read[E, Unit]`. |
| `Read[E, A]` | Read `state`, `id`, `context` and `now`. Return an `A` or reject the request with `E`. |
| `Decide[E, A]` | Also change state, emit events and schedule commands. In a [state machine](./state-machines.md#shared-cases), it can't change the state, but it can return the next one. |

For a long command, move the case body into a method with a concrete reply type, like `checkOut(): Decide[CheckoutError, Receipt]`. If you return the wrong value, the compiler can tell you it expected a `Receipt` instead of the generic `A` in `handle`.

## Queries

A query reads one instance and either returns a value or rejects the request. Define it as a method on the aggregate with the return type `Query[E, A]`. Use `Query[Nothing, A]` if the query can always answer.

```scala
def status(order: OrderId): Query[NotYourOrder, Status] = query(order) {
  mustBeCustomer
  state.status
}
```

A caller asks for the status with `shop.query(Order.status(order), ann)`. The query can reuse `mustBeCustomer`, but the compiler rejects calls to `update`, `set`, `emit` or `schedule`.

A query sees the results of commands that have already returned, even on another server sharing the store. Another command can still arrive between the query and the caller's next request. Even if a query just returned `Status.Open`, `AddItem` has to check again.

## Listing instances

In an `Aggregate` or `StateMachine`, a public `val` declares a list without running a query.

```scala ignore
val all = queryAll(state.status)
val ofCustomer = queryAllBy(if (state.isCheckedOut) state.customer else None)(state.status)
val byProduct = queryAllBy(state.items.keySet)(state.status)
```

`all` lists every saved order. `ofCustomer` groups orders by customer and skips open orders because their key is `None`. `byProduct` lists an order once under each product it contains. All three can only read `state`, so every caller sees the same data.

```scala ignore
val page = shop.query(Order.ofCustomer(ann).newest(10))
```

PureDomain stores the order id in one row per key and reads only the states on the requested page. `page.values` holds `(OrderId, Order.Status)` pairs. `newest` and `oldest` sort by the first save, when Ann added the first item. Pass `page.next` as `after` until it is `None`.

Use a [view](./views.md) for totals, logs, data from several aggregates or orders sorted by checkout time. An `EventSourced` aggregate also needs a view to list its instances.

See [Deploying changes](./deploying-changes.md#lists-by-key) when you add a `queryAllBy` list or change its keys.

## Emitting events

An **event** records something that happened when an aggregate accepted a command. Define an `Event` type on the aggregate. The shop defines three events for an order.

```scala
enum Event {
  case Placed(customer: Customer, items: Map[Sku, Int], total: Money)
  case Paid(customer: Customer, items: Map[Sku, Int], payment: String)
  case Cancelled(customer: Customer, items: Map[Sku, Int], reason: String)
}
```

A command can call `emit` zero or more times. At checkout, `Order` emits one event.

```scala
emit(Event.Placed(context, state.quantities, state.total))
```

Use `emitAll(events)` to emit several events in order from a command or a [state machine transition](./state-machines.md#transitions). In an [event-sourced aggregate](./event-sourcing.md#apply-an-event-to-the-state), `evolve` applies each event in turn.

[Views](./views.md) and [policies](./policies.md) receive the instance id and the event. Include the facts they need from the state and context. The `Fulfillment` policy needs the quantities to reserve stock and the total to charge the customer.

::: tip Keep personal data out of events
Store details such as email addresses in a separate profile and refer to the customer by id in events. You can then [delete the profile](./runtime.md#deleting-an-instance) and keep the amounts in the payment history.
:::

## Checking invariants

Declare the rules that must always hold as [invariants](./invariants.md) on the aggregate. Write one test that calls `check()` on the model.
