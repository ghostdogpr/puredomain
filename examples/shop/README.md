# Shop

The [PureDomain](../../README.md) shop has two HTTP servers, one in [direct style with Ox](app/direct/src/main/scala/shop/app) and one with [ZIO](app/zio/src/main/scala/shop/app). Both run the same [business rules](domain/src/main/scala/shop) and use [Tapir](https://tapir.softwaremill.com) and Postgres.

## Shop diagram

The [model of the shop](domain/src/main/scala/shop/Shop.scala) generates this diagram with `Shop.mermaid`. An aggregate sends its events to views and policies. A policy calls capabilities, and sends commands to aggregates.

```mermaid
flowchart LR
  Inventory["Inventory<br><small>aggregate</small>"]:::aggregate
  Order["Order<br><small>aggregate</small>"]:::aggregate
  Delivery["Delivery<br><small>aggregate</small>"]:::aggregate
  Sales["Sales<br><small>view</small>"]:::view
  Orders["Orders<br><small>view</small>"]:::view
  Fulfillment{{"Fulfillment<br><small>policy</small>"}}:::policy
  Payments(["Payments<br><small>capability</small>"]):::capability
  Inventory --> Sales
  Order --> Orders
  Order --> Fulfillment
  Delivery --> Fulfillment
  Fulfillment --> Inventory
  Fulfillment --> Order
  Fulfillment --> Delivery
  Fulfillment --> Payments
  classDef aggregate fill:#ffe08a,stroke:#b8860b,color:#1d1a16
  classDef policy fill:#d9c2f0,stroke:#7e57b5,color:#1d1a16
  classDef view fill:#bfe3b4,stroke:#4a8b35,color:#1d1a16
  classDef capability fill:#f7c0cb,stroke:#c0566e,color:#1d1a16
```

## Delivery diagram

The [delivery state machine](domain/src/main/scala/shop/Delivery.scala) generates this diagram with `Delivery.mermaid`. It shows the commands that change the state of a delivery, and the final states are green. A [test](app/src/test/scala/shop/app/ReadmeSpec.scala) keeps both diagrams in sync with the code.

```mermaid
stateDiagram-v2
  direction LR
  [*] --> Waiting
  Waiting --> Ready : Prepare
  Ready --> Packed : Pack
  Ready --> Cancelled : Cancel
  Packed --> Shipped : Ship
  Packed --> Cancelled : Cancel
  Shipped --> Received : Receive
  Shipped --> Lost : ReportLost
  Received --> Returned : Return
  Returned --> [*]
  Cancelled --> [*]
  Lost --> [*]
  classDef active fill:#cfe2f7,stroke:#4a7fb5,color:#1d1a16
  classDef final fill:#bfe3b4,stroke:#4a8b35,color:#1d1a16
  class Waiting, Ready, Packed, Shipped, Received active
  class Returned, Cancelled, Lost final
```

## Run it

You need JDK 21 or later, sbt, Docker with Compose and curl.

Run these commands from the **root of the repository**. The requests below assume an empty shop. If you have run it before, see [how to reset the database](#stop-the-shop).

```console
$ docker compose up --detach --wait
$ sbt shopDirect/run
```

For the ZIO server, run `sbt shopZio/run` instead.

The server is ready when it prints `The shop is open on http://localhost:8080`. It connects to the database that [`compose.yaml`](../../compose.yaml) starts. The environment variables `DATABASE_URL`, `DATABASE_USER`, `DATABASE_PASSWORD` and `PORT` replace its settings.

## Place an order

In another terminal, add tea and mugs to the warehouse. The server looks up their prices in its catalog.

```console
$ curl -X POST localhost:8080/items/tea/restock \
  -H 'Customer: warehouse' \
  -d '{"quantity":20}'
{"sku":"tea","price":4.50,"stock":20}
$ curl -X POST localhost:8080/items/mug/restock \
  -H 'Customer: warehouse' \
  -d '{"quantity":5}'
{"sku":"mug","price":12.00,"stock":5}
```

The `Customer` header says who sends the request, a customer or the warehouse. It is the context of the commands, and a real shop would find it from a session or a token.

Ann adds two teas and a mug to order 42, and Bob can't read it.

```console
$ curl -X POST localhost:8080/orders/42/items \
  -H 'Customer: ann' \
  -d '{"sku":"tea","quantity":2}'
{"sku":"tea","quantity":2,"price":4.50}
$ curl -X POST localhost:8080/orders/42/items \
  -H 'Customer: ann' \
  -d '{"sku":"mug","quantity":1}'
{"sku":"mug","quantity":1,"price":12.00}
$ curl localhost:8080/orders/42 \
  -H 'Customer: bob'
{"error":"Order 42 belongs to another customer."}
```

She checks out. The `Idempotency-Key` is the id of the command, so she gets the same receipt when she sends the request again.

```console
$ curl -X POST localhost:8080/orders/42/checkout \
  -H 'Customer: ann' \
  -H 'Idempotency-Key: checkout-42'
{"order":"42","customer":"ann","items":[{"sku":"tea","quantity":2,"price":4.50},{"sku":"mug","quantity":1,"price":12.00}],"total":21.00}
$ curl -X POST localhost:8080/orders/42/checkout \
  -H 'Customer: ann' \
  -H 'Idempotency-Key: checkout-42'
{"order":"42","customer":"ann","items":[{"sku":"tea","quantity":2,"price":4.50},{"sku":"mug","quantity":1,"price":12.00}],"total":21.00}
```

In the background, `Fulfillment` reserves the items, charges Ann and pays the order. The bank is a fake that runs in the server and accepts every charge. The terminal of the server shows `The bank charges ann 2100 cents for 42.`, and a moment later the order is paid and the teas are sold. Repeat these reads until the delivery is ready and the sale appears before you continue.

```console
$ curl localhost:8080/orders/42 \
  -H 'Customer: ann'
{"order":"42","status":"paid","payment":"pay-42","items":[{"sku":"tea","quantity":2,"price":4.50},{"sku":"mug","quantity":1,"price":12.00}],"total":21.00,"delivery":"ready"}
$ curl localhost:8080/items/tea/sales \
  -H 'Customer: ann'
{"reserved":0,"sold":2}
$ curl localhost:8080/items/tea \
  -H 'Customer: ann'
{"sku":"tea","price":4.50,"stock":18}
```

## Delivery and returns

The warehouse packs and ships the order. It can't be received before it is shipped, and only Ann can receive it. Successful delivery updates return HTTP 204 with an empty body.

```console
$ curl -X PATCH localhost:8080/orders/42/delivery \
  -H 'Customer: warehouse' \
  -d '{"status":"packed","parcels":1}'
$ curl -X PATCH localhost:8080/orders/42/delivery \
  -H 'Customer: ann' \
  -d '{"status":"received"}'
{"error":"The delivery is packed, so this change isn't possible."}
$ curl -X PATCH localhost:8080/orders/42/delivery \
  -H 'Customer: warehouse' \
  -d '{"status":"shipped","tracking":"XY123"}'
$ curl -X PATCH localhost:8080/orders/42/delivery \
  -H 'Customer: bob' \
  -d '{"status":"received"}'
{"error":"This delivery belongs to another customer."}
$ curl -X PATCH localhost:8080/orders/42/delivery \
  -H 'Customer: ann' \
  -d '{"status":"received"}'
$ curl localhost:8080/orders/42 \
  -H 'Customer: ann'
{"order":"42","status":"paid","payment":"pay-42","items":[{"sku":"tea","quantity":2,"price":4.50},{"sku":"mug","quantity":1,"price":12.00}],"total":21.00,"delivery":"received"}
```

Ann changes her mind and returns the order within 14 days. A moment later, the terminal of the server shows `The bank refunds pay-42.` The shop doesn't put the returned items back in stock.

```console
$ curl -X PATCH localhost:8080/orders/42/delivery \
  -H 'Customer: ann' \
  -d '{"status":"returned"}'
$ curl localhost:8080/orders/42 \
  -H 'Customer: ann'
{"order":"42","status":"paid","payment":"pay-42","items":[{"sku":"tea","quantity":2,"price":4.50},{"sku":"mug","quantity":1,"price":12.00}],"total":21.00,"delivery":"returned"}
$ curl localhost:8080/items/mug \
  -H 'Customer: ann'
{"sku":"mug","price":12.00,"stock":4}
```

## Order an item that's out of stock

Bob orders six mugs, but only four are left. A moment after he checks out, his order is cancelled, and he isn't charged.

```console
$ curl -X POST localhost:8080/orders/43/items \
  -H 'Customer: bob' \
  -d '{"sku":"mug","quantity":6}'
{"sku":"mug","quantity":6,"price":12.00}
$ curl -X POST localhost:8080/orders/43/checkout \
  -H 'Customer: bob' \
  -H 'Idempotency-Key: checkout-43'
{"order":"43","customer":"bob","items":[{"sku":"mug","quantity":6,"price":12.00}],"total":72.00}
$ curl localhost:8080/orders/43 \
  -H 'Customer: bob'
{"order":"43","status":"cancelled","reason":"mug is out of stock","items":[{"sku":"mug","quantity":6,"price":12.00}],"total":72.00}
```

## Stop the shop

Press Ctrl+C to stop the server. It closes its runtime and its connections, and sbt then prints an error with the exit code 130, because the process was interrupted. The orders are in Postgres, so they are still there when you start it again. The following command **deletes the example database and all its data**.

```console
$ docker compose down --volumes
```

To see what happens when two customers want the last item, try [the checkout walkthrough](https://ghostdogpr.github.io/puredomain/shop-checkout.html).
