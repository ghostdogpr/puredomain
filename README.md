# <img src="docs/public/puredomain.svg" height="34" alt="" align="top"> PureDomain

[![License](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](LICENSE)

PureDomain is a Scala 3 library for writing, testing and running business rules. You describe what a request can change, when to reject it and what should happen next. PureDomain handles persistence, concurrent requests and retries.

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

- The rules for a decision are in one place and read like the business describes them.
- With Scala's safe mode, the compiler rejects side effects in your rules.
- `check` tries sequences of commands and shows you how to reproduce any broken rule it finds.
- The runtime works in direct style or with ZIO and stores data in memory or in a [database](https://ghostdogpr.github.io/puredomain/stores).

PureDomain supports Scala 3.9.x LTS and later and requires JDK 21 or later.

### Consult the [Documentation](https://ghostdogpr.github.io/puredomain/) to learn how to use PureDomain.

### See it in action: [Blackbird Air](examples/airport/README.md), the departures board of an airline

[![The departures board of Blackbird Air, a boarding pass, and the cabin of a flight that is boarding](examples/airport/screenshot.png)](examples/airport/README.md)
