package app

import crucible.runtime.Store

/**
  * The store that the suites run on. The author of another one extends each abstract suite with their own `Stores`, as
  * `InMemorySpecs` does, to check that their store does what runtimes rely on.
  */
trait Stores {

  /**
    * A store that keeps nothing yet, and how a node connects to it. The suites connect once for each node, so that what a
    * connection keeps for itself, such as a counter or a lock, isn't shared as it would be between processes.
    */
  def open(): () => Store

  /**
    * The first node of a new store. Other nodes connect to it with `node()`.
    */
  protected def newStore(): WatchedStore = new WatchedStore(open())
}

trait InMemory extends Stores {
  def open(): () => Store = {
    val store = Store.inMemory()
    () => store
  }
}
