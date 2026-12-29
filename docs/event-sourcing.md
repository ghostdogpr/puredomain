# Event sourcing

An event-sourced [aggregate](./aggregates.md) keeps the events that led to its current state. In the [shop](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/domain/src/main/scala/shop/Inventory.scala), `Inventory` knows how many boxes of tea are available and which orders have reservations. To count every box sold since the shop opened, a new [sales view](./events-and-views.md#adding-or-changing-a-view) can replay the inventory's history.

Use `EventSourced` when you need that history. A regular `Aggregate` can also emit events for views and policies.

## Decide which events to emit

`Inventory` extends `EventSourced[Sku, Unit]`. Each product has its own history. Define [commands and replies](./aggregates.md#commands-and-replies) as you would for an `Aggregate`. In `handle`, change the state by calling `emit`. There is no `update` or `set`.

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

Suppose the shop has five boxes of tea and Ann reserves three. The checks pass and `emit` applies the event immediately. The last line reads the new stock, so Ann's reservation returns `2`. If Bob then asks for three boxes, his reservation fails and adds nothing to the history.

## Apply an event to the state

Define `evolve` to compute the next state from the previous state and one event. PureDomain calls it both when you emit an event and when it replays the history.

```scala
def evolve(state: State, event: Event): State = event match {
  case Event.Restocked(quantity)       => state.restock(quantity)
  case Event.Reserved(order, quantity) => state.reserve(order, quantity)
  case Event.Released(order, _)        => state.release(order)
  case Event.Sold(order, _)            => state.sell(order)
}
```

Check stock in `handle`. By the time `evolve` sees `Reserved`, the reservation has already happened. It can't reject the event. If `evolve` needs a value from `id`, `context` or `now`, include it in the [event](./aggregates.md#emitting-events).

## Snapshots

A **snapshot** saves the state of one instance at a point in its history. If the last snapshot covers 100 events and the history now contains 105, the runtime only needs to replay the last five to load the instance. The full history remains available to views.

By default, the runtime saves a snapshot in the background every 100 events per instance. If an existing history already has that many events, the runtime saves the first snapshot the next time it loads the instance. To change the interval, add `override val snapshotEvery = 1000` to the aggregate. The interval must be at least 1.

PureDomain derives a [JSON codec](./runtime.md#opening-and-closing-a-runtime) for `State` by default. If the runtime can't read a snapshot or none exists, it replays the full history from `initial`.

::: warning Changing the rules for replay
The runtime keeps using any snapshot it can read, even after you change `initial` or `evolve`. Before [deploying a change](./deploying-changes.md#changes-to-event-replay), check that loading an old snapshot and applying later events gives the same result as a full replay.
:::
