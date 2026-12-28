# Aggregates

An **aggregate** owns a piece of the business's state and defines the rules for changing it. It handles commands, answers queries and can emit events or schedule commands for later.

Each instance has its own id. A command can change only the instance it addresses. When several commands reach the same instance at once, PureDomain guarantees the same result as if it had handled them one after another. This holds across servers that share a store.

## Identity and context

Declare an aggregate as an object that extends `Aggregate[I, C]`. The first type identifies the instance. The second is the **context** the application supplies with each command or query. If your aggregate needs no context, use `Unit` as its second type parameter.

```scala
final case class OrderId(value: String)

final case class Customer(name: String) extends User

object Order extends Aggregate[OrderId, Customer] {

  // Define the state, commands and rules here.
}
```

In the [example shop](https://github.com/ghostdogpr/puredomain/tree/main/examples/shop/domain/src/main/scala/shop), `OrderId` identifies the order and `Customer` identifies the customer making the request. A `Customer` is a `User`, like the warehouse that handles the [deliveries](./state-machines.md#states-and-commands). The same customer can have several orders, each with its own state.

Choose the id by asking which requests must see each other's changes. Payment and cancellation compete for the same order, so both go to its `OrderId`. Two different orders can compete for the last item in stock. That decision belongs to `Inventory`, which keeps one instance per product code (`Sku`).

## State

Define `State` with the data needed to decide the next command or answer a query. Define `initial` for an id the aggregate hasn't seen before.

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

An order starts open, with no customer and no items. Adding the first item assigns the order to a customer. The order calculates the total from its items and their prices, so it never has to keep a separate total in sync.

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
case RemoveItem(sku: Sku)                           extends Command[EditError, Unit]
case CheckOut                                       extends Command[CheckoutError, Receipt]
case Pay(payment: String)                           extends Command[PaymentError, Unit]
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

Use `update` to apply a function to the current state, or `set(newState)` to replace it. Subsequent reads of `state` see the new value. The last expression in the case gives the reply.

```scala
case Command.AddItem(sku, quantity, price) =>
  mustBeOpenToCustomer
  mustFit(sku, quantity)
  update(_.assignTo(context).add(sku, quantity, price))
  state.quantityOf(sku)
```

`AddItem` returns the new quantity of the item as an `Int`. If the order already contains two boxes of tea and the customer adds one, `state.quantityOf(sku)` returns three.

**When a command is rejected, PureDomain discards all its changes**, including earlier updates, events and scheduled commands.

## Reusable rules

`ensure(condition, error)` rejects the request if the condition is false. `ensureNot(condition, error)` rejects it if the condition is true. `fail(error)` always rejects the request.

`option.orFail(error)` returns the value in `Some` or rejects the request with `error` for `None`. `either.orFail` returns the value in `Right` or rejects the request with the reason in `Left`.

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

To test a rule across commands, such as "a paid order never changes", [declare an invariant](./invariants.md).

## Queries

A query reads one instance and either returns a value or rejects the request. Define it as a method on the aggregate with the return type `Query[E, A]`. Use `Query[Nothing, A]` if the query can always answer.

```scala
def status(order: Id): Query[NotYourOrder, Status] = query(order) {
  mustBeCustomer
  state.status
}
```

Here `Id` is an alias for `OrderId`. A caller asks for the status with `shop.query(Order.status(order), ann)`. The query can reuse `mustBeCustomer`, but the compiler rejects calls to `update`, `set`, `emit` or `schedule`.

A query sees the results of commands that have already returned, even on another server sharing the store. Another command can still arrive between the query and the caller's next request. Even if a query just returned `Status.Open`, `AddItem` has to check again.

For a different way to look up the data, such as listing every order placed by one customer, use a [view](./events-and-views.md#listing-the-keys-of-a-view).

## Events and deadlines

To tell [views](./events-and-views.md) and [policies](./policies.md) what happened, define an `Event` type and call `emit` from the command handler.

Use `schedule` to [send a command to the same instance later](./time-and-deadlines.md#scheduling-a-command).

## Choosing between Aggregate and EventSourced

Use `Aggregate` when the current state is enough. PureDomain stores the latest state. A command can change the state without emitting an event. You can [fill a new view](./events-and-views.md#adding-or-changing-a-view) from the current states and keep it up to date with events.

If the rules depend on a fixed set of stages, consider a [state machine](./state-machines.md). It also stores just the current state.

Use `EventSourced` when you need the history. Every state change goes through an event. PureDomain keeps the full history to [populate a new view or rebuild an existing one](./events-and-views.md#adding-or-changing-a-view).

Commands, rules, queries and deadlines work the same way with both kinds of aggregate. In an event-sourced aggregate, `emit` changes state by calling `evolve` immediately. There is no `update` or `set`.

The shop's [inventory](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/domain/src/main/scala/shop/Inventory.scala) extends `EventSourced[Sku, Unit]`. Both commands below return the stock **after** the change.

```scala
case Command.Restock(quantity)        =>
  mustFit(quantity)
  emit(Event.Restocked(quantity))
  state.stock
case Command.Reserve(order, quantity) =>
  mustBePositive(quantity)
  ensure(state.stock >= quantity, OutOfStock(id, state.stock))
  emit(Event.Reserved(order, quantity))
  state.stock
```

Check the command in `handle` before calling `emit`. The job of `evolve` is to apply an event that already happened, including during replay. It can't reject the event.

```scala
def evolve(state: State, event: Event): State = event match {
  case Event.Restocked(quantity)       => state.restock(quantity)

  // Other cases handle reservations, releases and sales.
}
```

`evolve` receives only the previous state and the event. If it needs a value from `id`, `context` or `now`, include that value in the event when you emit it.

### Snapshots

The runtime automatically saves the state of each `EventSourced` instance in the background. To load the instance, it starts from the latest saved state, called a **snapshot**, and replays only the events that came after it. Without a snapshot, it replays the full history from `initial`.

By default, the runtime saves a snapshot every 100 events per instance. If an existing history already has that many events, the runtime saves the first snapshot the next time it loads the instance. To change the interval, add `override val snapshotEvery = 1000` to the aggregate. The interval must be at least 1.

As with `Aggregate`, `State` needs a [JSON codec](./runtime.md#opening-and-closing-a-runtime). PureDomain derives it by default. The runtime keeps using any snapshot it can read, even [after you change `initial` or `evolve`](./deploying-changes.md#what-can-survive-a-release).
