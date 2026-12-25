package app

import java.util.concurrent.Semaphore

import puredomain.runtime.Store

// The store that the suites run on. To check another store, extend each abstract suite with another `Stores`, as
// `InMemorySpecs` does.
trait Stores {

  // Gets a permit after each write and each take of the nodes of `newStore`, so that a test can wait for what they do.
  protected val activity = new Semaphore(0)

  // Opens an empty store, and returns how a node connects to it. If the nodes of a store connect to it separately, each
  // needs its own connection, so that the tests show whether they coordinate as they would between processes.
  def open(): () => Store

  // The first node of a new store. Its `node()` connects another one.
  protected def newStore(): WatchedStore = new WatchedStore(open(), activity)
}

trait InMemory extends Stores {
  def open(): () => Store = {
    val store = Store.inMemory()
    () => store
  }
}
