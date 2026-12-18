package app

import fixtures.{Gift, Wallet}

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

  test("the store in Postgres keeps the rejection of a state machine that its state doesn't accept in a receipt") {
    val node            = open()
    val (first, second) = (Runtime(Wallet, node()), Runtime(Wallet, node()))
    import Gift.{Command as Do, State}
    useRuntimes(first, second) {
      List(first, second).foreach { wallet =>
        assertEquals(Abort(wallet.send(Gift("a", Do.Spend(1)), id = "1")), Left(Gift.NotAllowed(State.Blank, Do.Spend(1))))
      }
    }
  }
}
