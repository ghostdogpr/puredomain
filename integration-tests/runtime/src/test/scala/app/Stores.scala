package app

import java.util.concurrent.Semaphore

import puredomain.runtime.Store

// Run the same suites for each store, as in InMemorySpecs.
trait Stores {

  // Gets a permit after each write and each take of the nodes of `newStore`, so that a test can wait for what they do.
  protected val activity = new Semaphore(0)

  // Give each node an independent connection so the tests exercise coordination across processes.
  def open(): () => Store

  protected def newStore(): WatchedStore = new WatchedStore(open(), activity)
}

trait InMemory extends Stores {
  def open(): () => Store = {
    val store = Store.inMemory()
    () => store
  }
}
