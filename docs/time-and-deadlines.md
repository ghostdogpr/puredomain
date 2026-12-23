# Time and deadlines

`now` gives you the time at which a command or query is handled. It stays the same throughout the decision.

You can use it to record when something happened or check whether a time limit has passed. With `schedule`, you can also arrange for a command to run later.

The [example shop](https://github.com/ghostdogpr/crucible/tree/main/examples/domain/src/main/scala/shop) checks whether a return falls within 14 days of delivery. It also schedules the cancellation of unpaid orders to release reserved stock.

## Reading the clock

`now` is a `java.time.Instant` with millisecond precision. Rules and [state machine transitions](/state-machines#time-and-context) can read it too.

When the shop accepts a delivery's `Receive` command, it records `now` in the `Received` state. Later, `Return` compares its own `now` with the recorded time, `at`.

```scala
case Received(payment, _, at)      => {
  case Return =>
    ensure(now.isBefore(at + 14.days), TooLate)
    emit(Event.Returned(payment))
    Returned
}
```

With `import crucible.*`, you can express durations in seconds, minutes, hours and days and add them to an `Instant` with `+`. A day is exactly 24 hours.

For a delivery received at 10:00 UTC on 1 June, a return at 09:59 UTC on 15 June succeeds. At 10:00 UTC, `isBefore` is false and the shop refuses the return with `TooLate`.

The clock belongs to the node handling the request. Clocks on different nodes can disagree, so timestamps alone can't tell you which of two commands ran first.

A [view](/events-and-views#choosing-keys-and-sources) reads `time`, the `now` of the command that emitted the event. A [policy](/policies) has neither `now` nor `time`. If it needs to know when something happened, include that time in the event.

## Scheduling a command

A **deadline** is a command an instance schedules for itself. It runs on the same instance with the original command's context.

At checkout, `Order` schedules its own cancellation.

```scala
update(_.checkOut)
emit(Event.Placed(context, state.quantities, state.total))
schedule(30.minutes)(Command.Cancel("unpaid"))
```

The 30 minutes start at the time `CheckOut` reads as `now`. If you already have the payment deadline as an `Instant` called `payBy`, you can write `schedule(payBy)(Command.Cancel("unpaid"))`. A time in the past or a delay of zero or less makes the command due immediately.

You can call `schedule` inside a command or a transition. Crucible saves the deadline together with the state change. If checkout is refused, it leaves no deadline. If the server stops after checkout succeeds, another runtime sharing the store can pick up the cancellation.

## When the deadline arrives

Once scheduled, a command can't be cancelled. It runs against the **current state** of the instance. `Order` uses the same rule for `Pay` and `Cancel`.

```scala
private def mustBeUnpaid: Rule[PaymentError] = {
  mustBeCustomer
  ensureNot(state.isPaid, AlreadyPaid(id))
  ensure(state.status == Status.Placed, NotPlaced(id))
}
```

The scheduled `Cancel` runs with the customer who checked out, so it passes `mustBeCustomer`. The outcome depends on the order's status.

| Status when `Cancel` runs | Outcome |
| --- | --- |
| `Placed` | The order is cancelled and the [fulfillment policy](/policies#handling-the-outcome) releases the stock. |
| `Paid` | The order refuses `Cancel` with `AlreadyPaid`. |
| `Cancelled` | The order refuses `Cancel` with `NotPlaced`. |

### Enforcing a strict cutoff

A scheduled command never runs before it's due, but it can run late. A restart, for example, can delay it. Suppose checkout is at 10:00 and cancellation is due at 10:30. At 10:31, the runtime handles `Pay` before `Cancel`. The payment succeeds because `mustBeUnpaid` checks the customer and the order's status without looking at the clock.

To refuse payments from 10:30 onwards, store `payBy = now + 30.minutes` in the order at checkout and check `now.isBefore(payBy)` in `Pay`. Keep the time check out of `mustBeUnpaid` because `Cancel` still needs to succeed after the cutoff.

## Refusals and failures

A refusal ends the scheduled command. If the command throws, the application runtime logs the error and tries again after 30 seconds. It keeps retrying while the command throws. Other deadlines can run in the meantime.

If a second command must wait for the first to succeed, schedule it from the first command. Giving it a later time alone doesn't guarantee that order.

## Advancing time in tests

`TestRuntime` starts at `1970-01-01T00:00:00Z`. Read the clock with `shop.now`. Only `advance` moves it. Each scheduled command and policy retry that becomes due runs at its own time along the way.

To test cancellation in isolation, run just `Order`. Leaving `Fulfillment` out of the model keeps the order unpaid. In a MUnit test with the shop types in scope, check the status a minute before the deadline and again when it's due.

```scala ignore
import crucible.*
import crucible.testkit.*
import Order.Command.{AddItem, CheckOut}

val shop = TestRuntime(Model(Order))
val order = OrderId("42")
val ann = Customer("ann")
def status = shop.query(Order.status(order), ann)

val addTea = AddItem(Sku("tea"), 3, Money(450))
shop.send(Order(order, addTea), ann)
shop.send(Order(order, CheckOut), ann)

shop.advance(29.minutes)
assertEquals(status, Right(Order.Status.Placed))

shop.advance(1.minute)
assertEquals(status, Right(Order.Status.Cancelled("unpaid")))
```

If a scheduled command throws, the exception reaches the test on the call that runs it.

`check` [tries sequences of commands against your invariants](/modelling#can-we-overbook-a-lesson) with the clock fixed at the starting time. Use `advance` to test rules that depend on time passing.
