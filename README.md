# <img src="docs/public/crucible.svg" height="34" alt="" valign="middle">&nbsp; Crucible

[![License](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](LICENSE)

Crucible is a Scala 3 library for writing, testing and running business rules. You describe what a request can change, when to reject it and what should happen next. Crucible handles persistence, concurrent requests and retries.

Here's the entire checkout rule from the [example shop](examples/shop/domain/src/main/scala/shop/Order.scala).

```scala
private def checkOut(): Decide[CheckoutError, Receipt] = {
  mustBeOpenToCustomer
  ensure(state.items.nonEmpty, EmptyOrder(id))
  update(_.checkOut)
  emit(Event.Placed(context, state.quantities, state.total))
  schedule(30.minutes)(Command.Cancel("unpaid"))
  Receipt(id, context, state.items, state.total)
}
```

The customer gets a receipt. A [policy](examples/shop/domain/src/main/scala/shop/Fulfillment.scala) reacts to `Placed` by reserving stock and charging the customer. Thirty minutes later, Crucible sends the scheduled `Cancel` command. What if the customer has already paid?

The order rejects the cancellation. The shop also states a broader rule that applies to every command.

```scala
onCommand("a paid order never changes") {
  case _ if before.isPaid => after == before
}
```

- **Review the rules in one place.** The order decides who can change it and when. A missed deadline, a declined card and an out-of-stock item all trigger the same cancellation rule.
- **Let the compiler catch mistakes.** Enable Scala's safe mode and the compiler will reject side effects in your rules, whether you or a coding agent wrote the code.
- **Find bugs your tests missed.** [`Shop.check()`](docs/invariants.md#searching-for-a-violation) chooses sample commands and tries them in different orders. If a change allows cancellation after payment, it can show you how to reproduce the bug.

## Try it

Crucible requires Scala 3.9 or later and JDK 21 or later. Until the first release on Maven Central, try it from the root of this repository, with sbt.

[![The departures board of Crucible Air, a boarding pass, and the cabin of a flight that is boarding](examples/airport/screenshot.png)](examples/airport/README.md)

[Crucible Air](examples/airport/README.md) is the departures board of an airline. Flights leave every 30 seconds, and you can book a seat, wait on standby and board. It needs Node.js 22.12 or later to build its page, but no database.

```sh
npm --prefix examples/airport/web ci
npm --prefix examples/airport/web run build
sbt airportApp/run
```

Then open http://localhost:8080.

The documentation uses a smaller example, a shop. Its tests use an in-memory store.

```sh
sbt shopDomain/test
```

[Run the shop](examples/shop/README.md) with Postgres and send requests to either the Ox or the ZIO server. Both run the same business rules.

## Documentation

- [Getting started](docs/getting-started.md) walks you through a bank account and a bug that `check` catches.
- [Why Crucible?](docs/why-crucible.md) explains the design and when it fits.
- [Modelling your business](docs/modelling.md) builds a booking system with commands, events, a policy and a view.
- [Project setup](docs/project-setup.md) covers dependencies for [testing](docs/testing.md) and [running your model](docs/runtime.md).

The documentation site will go live at `https://ghostdogpr.github.io/crucible/` with the first release. To run the tutorials from source, publish the JVM modules locally and replace `@VERSION@` in the snippets with `docs`.

```sh
sbt ';set ThisBuild / version := "docs";...@platform=jvm/publishLocal'
```
