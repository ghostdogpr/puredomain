# Test runtime

`TestRuntime` runs your model in memory with the same engine as the application. You choose which parts of the model to run, how external services respond and when time passes.

| What do you want to test? | What to use |
| --- | --- |
| What would checkout change in the order? | [`inspect`](#inspecting-a-command) runs the decision without saving it. |
| Did the customer pay and the sales total change? | [`send`](#following-a-command-through-the-model) runs the work due now, including policies and views. |
| What if the bank is offline for a minute? | [`advance`](#testing-a-retry) moves the clock and runs retries and deadlines. |
| Can any command leave the stock negative? | [`check`](./invariants.md#searching-for-a-violation) tries sequences of commands against your invariants. |

## Setting up a test

Add [`puredomain-testkit` to your test dependencies](./getting-started.md#set-up-the-project). Create a fresh runtime in each test so it starts with an empty store and its own clock.

To test just the rules of an order, use `TestRuntime(Model(Order))`. To include the `Fulfillment` policy and the `Sales` view, run the full `Shop` model. The policy needs a `Payments` implementation. You can give it a fake that records charges and lets you take the bank offline.

The snippets below go inside a single MUnit test in the [shop](https://github.com/ghostdogpr/puredomain/tree/main/examples/shop/domain/src/main/scala/shop) package.

```scala ignore
import puredomain.*
import puredomain.testkit.*
import Order.Command.{AddItem, CheckOut}

class TestPayments extends Payments {
  var isDown = false
  var charges = List.empty[Money]

  def charge(
    order: OrderId,
    customer: Customer,
    amount: Money
  )(using CallKey): Payment = {
    if (isDown) throw new IllegalStateException("bank offline")
    charges = charges :+ amount
    Payment.Charged(s"pay-${order.value}")
  }

  def refund(payment: String)(using CallKey): Unit =
    throw new AssertionError("unexpected refund")
}
```

An outage makes `charge` throw, so the runtime [retries the policy](./policies.md#retries). To simulate a declined card, return `Payment.Declined("insufficient funds")` instead. The shop will cancel the order. An unexpected refund fails the test immediately because the test runtime lets an uncaught `AssertionError` reach the test.

## Sending commands

Ann adds three boxes of tea at 450 cents each. Bob tries to check out her order.

```scala ignore
val payments = TestPayments()
val shop = TestRuntime(Shop, payments)
val ann = Customer("ann")
val order = OrderId("42")
val tea = Sku("tea")

shop.send(Inventory(tea, Inventory.Command.Restock(20)))
val addTea = Order(order, AddItem(tea, 3, Money(450)))
assertEquals(shop.send(addTea, ann), Right(3))

val checkout = Order(order, CheckOut)
val bob = Customer("bob")
assertEquals(shop.send(checkout, bob), Left(Order.NotYourOrder(order)))
```

`send` returns the command's reply in `Right` or its rejection in `Left`. Ann gets the new quantity of tea in her order. Bob's request leaves the order open.

## Inspecting a command

`inspect` runs the aggregate's decision against its current state. It saves nothing, runs no policies or views and schedules no deadlines. You can check the event that would start fulfillment without charging Ann. A `query` afterwards still sees the open order.

```scala ignore
def status = shop.query(Order.status(order), ann)
val decision = shop.inspect(checkout, ann)

assertEquals(decision.before.status, Order.Status.Open)
assertEquals(decision.after.status, Order.Status.Placed)
assertEquals(
  decision.events,
  Vector(Order.Event.Placed(ann, Map(tea -> 3), Money(1350)))
)
assertEquals(status, Right(Order.Status.Open))
```

`decision.result` holds the reply or rejection. If the command is rejected, `after` equals `before` and `events` is empty. `inspect` skips invariant checks.

## Following a command through the model

When your test calls `send`, the runtime finishes all work due now before returning. You can check a policy's calls and read a view immediately, even when the policy sent more commands.

Suppose the bank is down at checkout. The shop reserves the tea, but the charge has to wait for a retry.

```scala ignore
payments.isDown = true
val result = shop.send(checkout, ann)

assertEquals(result.map(_.total), Right(Money(1350)))
assertEquals(payments.charges, Nil)
assertEquals(shop.read(Sales(tea)), Sales.Item(reserved = 3, sold = 0))
```

`send` still returns `Right` because `Order` accepted checkout. The exception from `charge` triggers a retry. The test runtime doesn't log failed attempts.

If a view or a scheduled command throws, the exception reaches the test on the call that runs it.

Use the same `status` query to see whether Ann has paid. For details the application doesn't expose, `state` gives you the aggregate's current state.

```scala ignore
assertEquals(status, Right(Order.Status.Placed))
assertEquals(shop.state(Inventory, tea).reservationOf(order), 3)
```

## Testing a retry

Bring the bank back and [advance the test clock](./time-and-deadlines.md#advancing-time-in-tests) to the first retry, one second later. Check that the shop charged Ann once, marked the order as paid and moved the three boxes from reserved to sold.

```scala ignore
payments.isDown = false
shop.advance(1.second)

assertEquals(payments.charges, List(Money(1350)))
assertEquals(status, Right(Order.Status.Paid("pay-42")))
assertEquals(shop.read(Sales(tea)), Sales.Item(reserved = 0, sold = 3))
```

To test a longer outage, leave the bank offline and advance past the last retry. The shop's policy has no recovery case, so the failed event should appear in [`shop.deadLetters`](./policies.md#dead-letters). If your policy handles the event in [`onFailure`](./policies.md#when-a-policy-gives-up), check what that case did instead.

To test [deletion](./runtime.md#deleting-an-instance) after the sale, call `shop.delete(Inventory, tea)`. You can immediately check that `shop.state(Inventory, tea)` equals `Inventory.initial` and `shop.read(Sales(tea))` still counts the three boxes sold.

## Checking invariants

The test runtime checks the aggregate's [invariants](./invariants.md) before saving each accepted command, including scheduled commands and those sent by policies. If a rule fails, the test gets an `AssertionError` naming the rule. The runtime leaves that command unsaved.

To have the testkit try other sequences, [run `check`](./invariants.md#searching-for-a-violation).
