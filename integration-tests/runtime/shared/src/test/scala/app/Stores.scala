package app

import crucible.runtime.{InMemoryStore, Store}

/**
  * The store that the suites run on. The author of another one extends each abstract suite with their own `Stores`, as
  * `InMemorySpecs` does, to check that their store does what runtimes rely on.
  */
trait Stores {

  /**
    * What the store keeps.
    */
  type Kept

  /**
    * How the store keeps a text. The suites turn the values of their models into texts, so they need no other format.
    */
  given text: Store.Format[String, Kept]

  /**
    * A store that keeps nothing yet, and how a node connects to it. The suites connect once for each node, so that what a
    * connection keeps for itself, such as a counter or a lock, isn't shared as it would be between processes.
    */
  def open(): () => Store { type Stored = Kept }

  /**
    * The first node of a new store. Other nodes connect to it with `node()`.
    */
  protected def newStore(): WatchedStore[Kept] = new WatchedStore(open())
}

trait InMemory extends Stores {
  type Kept = Any

  given text: Store.Format[String, Any] = InMemoryStore.AsIs.any

  def open(): () => Store { type Stored = Any } = {
    val store = Store.inMemory()
    () => store
  }
}
