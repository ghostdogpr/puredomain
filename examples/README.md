# Examples

Each example is a service with its business rules in `domain` and its HTTP server in `app`. Its README explains how to run it.

## [Shop](shop)

A small shop, from the order to the return of a delivery. Customers order items, the shop reserves the stock and charges them, and the warehouse sends the parcels. You use it with curl. It runs on Postgres and has two servers with the same rules, one in direct style with Ox and one with ZIO. In [the checkout walkthrough](https://ghostdogpr.github.io/puredomain/shop-checkout.html), two customers want its last box of tea.

## [Blackbird Air](airport)

The departures of an airline, with a web page. You book a seat, wait on standby when a flight is full, and board when the gate opens, while the real weather delays or cancels flights. It keeps its data in memory by default, so it runs without a database.

[![The departures board, a boarding pass with its stamp, and the cabin of a flight that is boarding](airport/screenshot.png)](airport)
