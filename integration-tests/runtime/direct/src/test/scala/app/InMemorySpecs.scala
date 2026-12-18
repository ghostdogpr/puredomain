package app

import crucible.runtime.*

class InMemoryStoreSpec       extends StoreSpec with InMemory
class InMemoryConcurrencySpec extends ConcurrencySpec with InMemory
class InMemoryBackgroundSpec  extends BackgroundSpec with InMemory
class InMemoryPoliciesSpec    extends PoliciesSpec with InMemory
class InMemorySendingSpec     extends SendingSpec with InMemory {

  test("the store in memory keeps the values themselves, so they need no format") {
    val cells  = Runtime(Cells, Store.inMemory())
    val thread = Some(new Thread("kept"))
    useRuntimes(cells) {
      (1 to 2).foreach(_ => cells.send(Cell("a", Cell.Command.Set(thread)), id = "1"))
      assertEquals(cells.query(Cell.text("a")), thread.toString)
    }
  }
}
