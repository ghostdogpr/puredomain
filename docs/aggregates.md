# Aggregates

An **aggregate** owns a piece of the business's state and defines the rules for changing it. It handles commands, answers queries and can emit events or schedule commands for later.

Each instance has its own id. A command can change only the instance it addresses. When several commands reach the same instance at once, Crucible guarantees the same result as if it had handled them one after another. This holds across servers that share a store.

## Identity and context

Declare an aggregate as an object that extends `Aggregate[I, C]`. The first type identifies the instance. The second is the **context** the application supplies with each command or query. If your aggregate needs no context, use `Unit` as its second type parameter.

```scala
final case class OrderId(value: String)

final case class Customer(name: String)

object Order extends Aggregate[OrderId, Customer] {

  // Define the state, commands and rules here.
}
```

In the [example shop](https://github.com/ghostdogpr/crucible/tree/main/examples/domain/src/main/scala/shop), `OrderId` identifies the order and `Customer` identifies the customer making the request. The same customer can have several orders, each with its own state.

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

Declare commands in an `enum Command[+E, +A]`. Each case specifies the reasons it can refuse a request (`E`) and its reply on success (`A`). The compiler checks both against the implementation in `handle`.

Use a union type for multiple reasons. The shop names the combinations so it can reuse them.

```scala
type EditError     = NotYourOrder | CheckedOut
type CheckoutError = EditError | EmptyOrder
type PaymentError  = NotYourOrder | NotPlaced | AlreadyPaid
```

Here are three cases from the shop's `Command` enum.

| Declaration | Result |
| --- | --- |
| `case RemoveItem(sku: Sku) extends Command[EditError, Unit]` | Removes an item if the caller can edit the order. |
| `case CheckOut extends Command[CheckoutError, Receipt]` | Returns a receipt. An empty order is an additional reason for refusal. |
| `case Pay(payment: String) extends Command[PaymentError, Unit]` | Records the payment if the order is placed and unpaid and belongs to the caller. |

Use `Nothing` for a command that can't refuse and `Unit` for one that has no value to return. The shop's `Inventory.Command.Release` has both properties. If there's no reservation to release, it leaves the stock unchanged.

## Handling a command

Define `def handle[E, A](command: Command[E, A]): Decide[E, A]` and match on the command. Each case can read four values.

| Value | Meaning |
| --- | --- |
| `state` | The current state of this instance. |
| `id` | The instance's id, of type `I`. |
| `context` | The value of type `C` supplied by the caller. |
| `now` | The time of the decision as a `java.time.Instant`. It stays the same throughout the decision. |

Use `update` to apply a function to the current state, or `set(newState)` to replace it. Subsequent reads of `state` see the new value. The last expression in the case gives the reply.

```scala
case Command.AddItem(sku, quantity, price) =>
  mustBeOpenToCustomer
  mustFit(sku, quantity)
  update(_.assignTo(context).add(sku, quantity, price))
  state.quantityOf(sku)
```

`AddItem` returns the new quantity of the item as an `Int`. If the order already contains two boxes of tea and the customer adds one, `state.quantityOf(sku)` returns three.

**A refusal discards all changes made by that command**, including earlier updates, events and scheduled commands.

## Reusable rules

Use `ensure(condition, error)` to refuse when a condition is false, `ensureNot(condition, error)` to refuse when it's true, or `fail(error)` to refuse unconditionally.

Use `option.orFail(error)` to extract a value from an `Option` or refuse if it's empty. For an `Either`, `either.orFail` returns the value in `Right` or refuses with the reason in `Left`.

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
| `Rule[E]` | Check a condition and refuse with `E`. This is shorthand for `Read[E, Unit]`. |
| `Read[E, A]` | Read `state`, `id`, `context` and `now`. Return an `A` or refuse with `E`. |
| `Decide[E, A]` | Also change state, emit events and schedule commands. |

## Invariants

An aggregate can also declare [invariants](/invariants), conditions that must always hold. For example, a paid order must never change. Crucible checks these conditions during testing.

## Queries

A query reads one instance and either returns a value or refuses. Define it as a method on the aggregate with the return type `Query[E, A]`. Use `Query[Nothing, A]` if the query can always answer.

```scala
def status(order: Id): Query[NotYourOrder, Status] = query(order) {
  mustBeCustomer
  state.status
}
```

Here `Id` is an alias for `OrderId`. A caller asks for the status with `shop.query(Order.status(order), ann)`. The query can reuse `mustBeCustomer`, but the compiler rejects calls to `update`, `set`, `emit` or `schedule`.

A query sees the results of commands that have already returned, even on another server sharing the store. Another command can still arrive between the query and the caller's next request. Even if a query just returned `Status.Open`, `AddItem` has to check again.

For a different way to look up the data, such as listing every order placed by one customer, use a [view](/modelling#which-lessons-have-i-booked). Views can combine events from many instances and may lag behind recent commands.

## Events and deadlines

Define `Event` when a command needs to announce what happened. Use `emit` to send an event to the views and policies in the model. Leave out `Event` if the aggregate emits nothing.

Use `schedule` to send a command to the same instance later, with the same context. You can pass a duration or an absolute `Instant`. The duration helpers, such as `30.minutes`, come from `import crucible.*`.

```scala
update(_.checkOut)
emit(Event.Placed(context, state.quantities, state.total))
schedule(30.minutes)(Command.Cancel("unpaid"))
```

The [checkout rule](/why-crucible#readable-code) changes the order's status, announces that the customer placed the order and schedules a cancellation. A policy reacts to `Placed` by sending a separate command to `Inventory` to reserve stock.

A scheduled command can run late and can't be cancelled, so it must check that it still applies. If the customer has paid in the meantime, the order refuses `Cancel`. The runtime leaves the order alone and doesn't retry the refused command.

## Choosing between Aggregate and EventSourced

Use `Aggregate` when the current state is enough. Crucible stores the latest state. A command can change the state without emitting an event. A new view receives only the events the aggregate emits from then on.

Use `EventSourced` when you need the history. Every state change goes through an event. Crucible keeps those events and can use them to populate a new view or rebuild an existing one. When an instance isn't in the cache, the runtime replays its history from `initial` to recover the current state.

Commands, rules, queries and deadlines work the same way with both kinds of aggregate. In an event-sourced aggregate, `emit` changes state by calling `evolve` immediately. There is no `update` or `set`.

The shop's [inventory](https://github.com/ghostdogpr/crucible/blob/main/examples/domain/src/main/scala/shop/Inventory.scala) extends `EventSourced[Sku, Unit]`. Both commands below return the stock **after** the change.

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

Check the command in `handle` before calling `emit`. The job of `evolve` is to apply an event that already happened, including during replay. It can't refuse the event.

```scala
def evolve(state: State, event: Event): State = event match {
  case Event.Restocked(quantity)       => state.restock(quantity)

  // Other cases handle reservations, releases and sales.
}
```

`evolve` receives only the previous state and the event. If it needs a value from `id`, `context` or `now`, include that value in the event when you emit it.
