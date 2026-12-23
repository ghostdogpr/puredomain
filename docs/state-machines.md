# State machines

A `StateMachine` is an [aggregate](/aggregates) with a fixed set of named states. Each state determines which commands are available. A **transition** describes what happens when the machine accepts a command and which state comes next. As with `Aggregate`, the runtime stores only the current state.

Use a state machine when the rules depend on the stage of a process. The [example shop](https://github.com/ghostdogpr/crucible/blob/main/examples/domain/src/main/scala/shop/Delivery.scala) accepts cancellations from the moment a delivery is ready to pack until it ships.

## States and commands

Declare a `StateMachine[I, C]` with the same [id and context](/aggregates#identity-and-context) as any other aggregate. Define `State` and `Command` as enums or sealed types.

```scala
object Delivery extends StateMachine[OrderId, Customer] {
  enum State {
    case Waiting
    case Ready(payment: String)
    case Packed(payment: String, parcels: Int)
    case Shipped(payment: String, parcels: Int, tracking: String)
    case Received(payment: String, by: Customer, at: Instant)
    case Returned
    case Cancelled(reason: String)
    case Lost(tracking: String)
  }

  // Commands and transitions go here.
}
```

Each state carries just the data available at that stage. A `Shipped` delivery always has a tracking number. A `Waiting` delivery doesn't need a field for one. Once the customer receives the delivery, the shop needs the time of receipt to decide whether a return is still possible.

Every state machine command returns `Unit` on success. If the command is unavailable in the current state, Crucible refuses it with `NotAllowed`.

`Error` and `Event` are optional. Define a shared `Error` type if transitions can refuse commands for other reasons. Define `Event` if transitions emit events. The shop emits an event for each outcome that calls for a refund.

```scala
enum Event {
  case Cancelled(payment: String)
  case Lost(payment: String)
  case Returned(payment: String)
}

enum Error {
  case NoParcels
  case TooLate
}

enum Command {
  case Prepare(payment: String)
  case Pack(parcels: Int)
  case Ship(tracking: String)
  case Receive
  case Return
  case ReportLost
  case Cancel(reason: String)
}
```

If callers need a different reply for each command, such as a receipt for checkout and a quantity for adding an item, use [`Aggregate`](/aggregates#commands-and-replies).

## Transitions

Define `machine` with `states(initial)`. The outer cases match the current state and the inner cases match the command. The last expression of a transition is the next state.

```scala
import Command.*
import Error.*
import State.*

val machine = states(Waiting) {
  case Waiting                       => {
    case Prepare(payment) => Ready(payment)
  }
  case Ready(payment)                => {
    case Pack(parcels)  =>
      ensure(parcels > 0, NoParcels)
      Packed(payment, parcels)
    case Cancel(reason) =>
      emit(Event.Cancelled(payment))
      Cancelled(reason)
  }

  // The remaining states follow.
}
```

`states(Waiting)` sets the initial state. When the order is paid, the shop sends `Prepare` with the payment id. The delivery becomes `Ready`. A successful `Pack` carries that payment id forward and adds the parcel count.

Return `state` to accept a command and stay in the current state. Crucible sets the state from the value you return, so there's no `set` or `update` inside a transition.

A transition can [emit events and schedule commands](/aggregates#events-and-deadlines). When the shop cancels a delivery, the event carries the payment id so a policy can refund the customer. The new state keeps the reason for cancellation.

## Refusing a command

Send a command as you would to any aggregate, for example `shop.send(Delivery(order, Pack(2)), ann)`. The refusal type is `Delivery.NotAllowed | Delivery.Error`.

| Current state | Command | Result |
| --- | --- | --- |
| `Waiting` | `Pack(1)` | `NotAllowed(Waiting, Pack(1))`. Packing isn't available yet. |
| `Ready("pay-42")` | `Pack(0)` | `NoParcels`. The delivery needs at least one parcel. |
| `Ready("pay-42")` | `Pack(2)` | The delivery becomes `Packed("pay-42", 2)`. The caller receives `()`. |

A refused command leaves the state unchanged, emits no events and schedules no commands.

### Guards and `ensure`

Crucible tries cases in declaration order. If a pattern or an `if` guard doesn't match, it tries the next matching case. This can be another command case or a later case for the same state. If no case matches, the caller gets `NotAllowed` with the current state and the command.

Use a guard when another case should get a chance to handle the command. Use `ensure` or `fail` when the caller should get a specific refusal. Once a transition refuses, Crucible stops looking.

For example, if the shop used `case Pack(parcels) if parcels > 0 =>` with no fallback, `Pack(0)` in `Ready` would give `NotAllowed`. The `ensure` in the shop's code tells the caller what's wrong by returning `NoParcels`.

## Shared cases

An outer pattern can name several states. For example, `case Ready(_) | Packed(_, _) =>` can share a transition that needs no payment id. In the shop, each case binds `payment` because the refund needs it.

A wildcard `case _ =>` applies only to states that another outer case names.

## Final states

A state that no outer case names is **final**. In `Delivery`, `Cancelled`, `Lost` and `Returned` accept no commands, even if you add a wildcard case.

[Queries](/aggregates#queries) still work in a final state. The shop exposes the current state through a query that can always answer.

```scala
def status(order: Id): Query[Nothing, State] = query(order)(state)
```

## Time and context

Transitions can read `id`, `context` and `now`. The shop records the customer and the time when it accepts `Receive`. It then compares the time of a return request with the recorded time.

```scala
case Shipped(payment, _, tracking) => {
  case Receive    => Received(payment, context, now)
  case ReportLost =>
    emit(Event.Lost(payment))
    Lost(tracking)
}
case Received(payment, _, at)      => {
  case Return =>
    ensure(now.isBefore(at + 14.days), TooLate)
    emit(Event.Returned(payment))
    Returned
}
```

`isBefore` makes the deadline exclusive. A return one minute before the deadline succeeds. At exactly 14 days the delivery refuses `Return` with `TooLate` and emits no `Returned` event.

## Compile-time checks

Crucible reads the transitions at compile time. It reports states that can't be reached from the initial state and cases that earlier cases always handle.

For example, remove the `ReportLost` transition but keep `Lost` in `State`. The compiler reports the missing path.

```text
The graph of Delivery has problems:
  - Lost can't be reached from the initial state.
    (Delivery.scala:16)
```

If you move the packing logic into a helper, give it the return type [`Read[Error, Packed]`](/aggregates#reusable-rules). This tells the compiler that a successful transition leads to `Packed`. If several destinations are possible, use a union of their types.

Keep `emit` and `schedule` in the transition. You can't call a `Decide` helper here because it requires write access to the state.

These checks cover the structure of the machine. To test the rules inside the transitions, [declare invariants and run `check`](/modelling#can-we-overbook-a-lesson).

## Diagrams

`Delivery.mermaid` returns the machine as Mermaid text. The [project README](https://github.com/ghostdogpr/crucible#the-diagram-of-a-state-machine) shows how GitHub renders it. `Delivery.machine.graph` gives you the states and transitions as Scala values.

Each arrow below shows the command that moves a delivery between two states. Final states are green. The names after ✗ are the reasons a transition can refuse the command.

<img src="/delivery.svg" width="468" style="margin: 1.5rem auto" alt="Prepare, Pack, Ship, Receive and Return take a delivery from Waiting to Returned. Ready and Packed allow Cancel. Shipped allows ReportLost. Pack can refuse with NoParcels and Return with TooLate." />

The diagram shows possible transitions. It doesn't guarantee that a guard will ever match or that a command will pass every check.

If you move the packing logic into a helper returning `Read[Error, Packed]`, the diagram will also list `TooLate` under `Pack`, because Crucible considers every case of `Error`. Use `inline def` to let Crucible inspect the helper's body and show only the refusals it uses.
