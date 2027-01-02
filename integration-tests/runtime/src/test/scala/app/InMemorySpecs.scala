package app

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.duration.{Duration, DurationInt}

import puredomain.runtime.Store
import puredomain.runtime.Store.{Key, Schedule}

class InMemoryStoreSpec extends StoreSpec with InMemory {
  test("a key is taken while others are written all the time, even when many keys wait") {
    val store        = Store.inMemory()
    val (first, end) = (new CountDownLatch(1), new AtomicBoolean(false))
    store.write(schedule = (1 to 100000).map(n => Key("1", n.toString) -> Schedule.Wake(1.hour)).toMap): Unit
    store.write(schedule = Map(Key("1", "0") -> Schedule.Wake(Duration.Zero))): Unit
    val writer       = Thread.ofPlatform().start { () =>
      // It gives up in the end, so that a take that waits for it ends too.
      val limit = System.nanoTime() + 10.seconds.toNanos
      while (!end.get && System.nanoTime() < limit) {
        store.write(put = Map(Key("2", "1") -> "1")): Unit
        first.countDown()
      }
    }
    try {
      assert(first.await(10, SECONDS))
      assertEquals(store.take(Set("1"), 1.minute, limit = 1).map(_._1), Vector(Key("1", "0")))
      assert(writer.isAlive)
    } finally {
      end.set(true)
      writer.join()
    }
  }
}

class InMemoryConcurrencySpec  extends ConcurrencySpec with InMemory
class InMemoryTransactionsSpec extends TransactionsSpec with InMemory
class InMemoryRebuildSpec      extends RebuildSpec with InMemory
class InMemoryFillSpec         extends FillSpec with InMemory
class InMemoryIndexSpec        extends IndexSpec with InMemory
class InMemoryDeletionSpec     extends DeletionSpec with InMemory
