package app

import crucible.runtime.*

class PostgresStoreSpec       extends StoreSpec with Postgres
class PostgresConcurrencySpec extends ConcurrencySpec with Postgres
class PostgresBackgroundSpec  extends BackgroundSpec with Postgres
class PostgresPoliciesSpec    extends PoliciesSpec with Postgres
class PostgresSendingSpec     extends SendingSpec with Postgres {

  test("the store in Postgres derives the formats of a model, and a node reads what another wrote as it is, however large") {
    val node            = open()
    val (first, second) = (Runtime(Baskets, node()), Runtime(Baskets, node()))
    val many            = (1 to 2000).map(_.toString).toSet
    useRuntimes(first, second) {
      first.send(Basket("emptied", Basket.Command.Empty))
      first.send(Basket("filled", Basket.Command.Fill(many)))
      assertEquals(second.query(Basket.contents("emptied")), Basket.State(Set.empty, None))
      assertEquals(second.query(Basket.contents("filled")).items, many)
    }
  }
}
