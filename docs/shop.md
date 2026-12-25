# The shop

Ann and Bob each put the last box of tea in their basket. Both get a receipt when they check out. How can you tell who bought the tea?

Run the [example shop](https://github.com/ghostdogpr/puredomain/tree/main/examples/shop) and follow both orders through checkout. The shop stores its data in Postgres. A simulated bank prints each charge in the server terminal.

## Start the shop

You need JDK 21 or later, sbt, Docker with Compose and curl. Clone the [PureDomain repository](https://github.com/ghostdogpr/puredomain) and run these commands from its root directory.

```sh
docker compose up --detach --wait
sbt shopDirect/run
```

This runs the [Ox server](https://github.com/ghostdogpr/puredomain/tree/main/examples/shop/app/direct). To try the [ZIO server](https://github.com/ghostdogpr/puredomain/tree/main/examples/shop/app/zio), use `sbt shopZio/run` in the second line. Both run the same [business rules](https://github.com/ghostdogpr/puredomain/tree/main/examples/shop/domain/src/main/scala/shop).

When you see `The shop is open on http://localhost:8080`, open a second terminal for the requests below. The server trusts the `Customer` header and passes the customer's identity to `Order` as its [context](./aggregates.md#identity-and-context).

::: warning Starting with an empty shop
Leftover stock can change who gets charged. If you've used the shop before, you can start fresh by **deleting all data in the example database**. Stop the server with Ctrl+C, run `docker compose down --volumes` from the repository root and repeat the two startup commands.
:::

## Put the tea in both baskets

The warehouse receives one box of tea. Check that the response shows `"stock":1`.

```sh
curl -X POST localhost:8080/items/tea/restock \
  -H 'Customer: warehouse' -d '{"quantity":1}'
```

Ann starts order 101 and Bob starts order 102. Each adds one box.

```sh
curl -X POST localhost:8080/orders/101/items \
  -H 'Customer: ann' -d '{"sku":"tea","quantity":1}'

curl -X POST localhost:8080/orders/102/items \
  -H 'Customer: bob' -d '{"sku":"tea","quantity":1}'
```

How many boxes are still available?

```sh
curl localhost:8080/items/tea -H 'Customer: bob'
```

```json
{"sku":"tea","price":4.50,"stock":1}
```

Adding an item changes only the customer's [order](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/domain/src/main/scala/shop/Order.scala). Neither customer has reserved the tea yet.

## Check out Ann's order

```sh
curl -X POST localhost:8080/orders/101/checkout \
  -H 'Customer: ann' -H 'Idempotency-Key: checkout-101'
```

```json
{
  "order": "101",
  "customer": "ann",
  "items": [{"sku": "tea", "quantity": 1, "price": 4.50}],
  "total": 4.50
}
```

The [checkout endpoint](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/app/direct/src/main/scala/shop/app/ShopRoutes.scala) sends `CheckOut` to order 101. The order emits `Placed` and [replies](./aggregates.md#commands-and-replies) with the receipt above.

A [policy](./policies.md) called [`Fulfillment`](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/domain/src/main/scala/shop/Fulfillment.scala) handles `Placed` in the background. It reserves the box, then charges Ann. Look for this line in the server terminal.

```text
The bank charges ann 450 cents for 101.
```

Once the bank accepts the charge, `Fulfillment` marks the order as paid. In response to `Paid`, the policy records the sale and asks the [delivery state machine](./state-machines.md) to prepare the order.

Read Ann's order. Repeat this request until you see `"status":"paid"` and `"delivery":"ready"`.

```sh
curl localhost:8080/orders/101 -H 'Customer: ann'
```

## Check out Bob's order

```sh
curl -X POST localhost:8080/orders/102/checkout \
  -H 'Customer: bob' -H 'Idempotency-Key: checkout-102'
```

Bob gets a receipt for 4.50 too. It confirms that he placed the order. To find out what happened to it, read his order.

```sh
curl localhost:8080/orders/102 -H 'Customer: bob'
```

If the status is still `placed`, repeat the read. Here's what you'll see once `Fulfillment` has tried to reserve the tea.

```json
{
  "order": "102",
  "status": "cancelled",
  "reason": "tea is out of stock",
  "items": [{"sku": "tea", "quantity": 1, "price": 4.50}],
  "total": 4.50
}
```

For both orders, `Fulfillment` asks the same [`Inventory` instance](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/domain/src/main/scala/shop/Inventory.scala) to reserve the tea. Ann's reservation took the last box, so `Inventory` rejects Bob's reservation with `OutOfStock`. `Fulfillment` cancels his order without calling the bank. Only Ann's charge appears in the server terminal.

::: tip Try the checkout again
Repeat Bob's checkout with the [same idempotency key](./runtime.md#retrying-a-request). You'll get the original receipt, even though the order is now cancelled.
:::

## Count the sales

The [`Sales` view](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/domain/src/main/scala/shop/Sales.scala) counts boxes as `Inventory` reserves and sells them. Once the [view catches up](./events-and-views.md#reading-a-view), you should see one sale and no outstanding reservations.

```sh
curl localhost:8080/items/tea/sales -H 'Customer: warehouse'
```

```json
{"reserved":0,"sold":1}
```

Press Ctrl+C in the server terminal. An exit code of 130 is normal here. Run `docker compose stop` to stop Postgres and keep the orders and sales totals.

## Explore the rules

For a walkthrough that goes beyond checkout, [pack, ship and return an order](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/README.md) and watch the bank issue a refund.

What if Ann and Bob check out at the same time? [Concurrent commands](./runtime.md#concurrent-commands) follows both reservations as they compete for the last box.

[`ShopStories.scala`](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/domain/src/test/scala/shop/ShopStories.scala) takes Bob's order a step further. What if the shop has already reserved his tea when it discovers there aren't enough mugs? The test checks that the tea goes back into stock.

You can run the shop's [tests](./testing.md) without Postgres or either server.

```sh
sbt shopDomain/test
```

The suite also runs `Shop.check()` to look for [invariant violations](./invariants.md#searching-for-a-violation). It finds the shop's restock limit on its own and tries deliveries of both 10,000 and 10,001 boxes. Expect [warnings about the state limit](./invariants.md#reading-the-result) for `Inventory` and `Order`. Both passed the checks in the states the testkit reached.

## Try another example

[Blackbird Air](https://github.com/ghostdogpr/puredomain/tree/main/examples/airport) is the departures board of an airline, with a web page. You can book a seat, wait on standby and board while the flights leave on their own, and the real weather delays or cancels some of them. It runs without a database.
