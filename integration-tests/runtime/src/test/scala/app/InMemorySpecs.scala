package app

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.duration.DurationInt

import puredomain.runtime.Store
import puredomain.runtime.Store.{Change, Key, Wake}

class InMemoryStoreSpec extends StoreSpec with InMemory {
  test("a key is taken while others are written all the time, even when many keys wait") {
    val store        = Store.inMemory()
    val (first, end) = (new CountDownLatch(1), new AtomicBoolean(false))
    (1 to 100000).foreach(n => store.write(Map(Key("1", n.toString) -> Change(wake = Some(Wake.Set(Some(1.hour)))))): Unit)
    store.write(Map(Key("1", "0") -> Change(wake = Some(Wake.Start)))): Unit
    val writer       = Thread.ofPlatform().start { () =>
      // It gives up in the end, so that a take that waits for it ends too.
      val limit = System.nanoTime() + 10.seconds.toNanos
      while (!end.get && System.nanoTime() < limit) {
        store.write(Map(Key("2", "1") -> Change(put = Some("1")))): Unit
        first.countDown()
      }
    }
    try {
      assert(first.await(10, SECONDS))
      assertEquals(store.take(Set("1"), 1.minute, limit = 1).map(_.key), Vector(Key("1", "0")))
      assert(writer.isAlive)
    } finally {
      end.set(true)
      writer.join()
    }
  }
}

class InMemoryConcurrencySpec  extends ConcurrencySpec with InMemory
class InMemoryTransactionsSpec extends TransactionsSpec with InMemory
class InMemoryBackgroundSpec   extends BackgroundSpec with InMemory
class InMemoryRebuildSpec      extends RebuildSpec with InMemory
class InMemoryFillSpec         extends FillSpec with InMemory
class InMemoryPoliciesSpec     extends PoliciesSpec with InMemory
class InMemoryLagSpec          extends LagSpec with InMemory
class InMemorySendingSpec      extends SendingSpec with InMemory
class InMemoryIsolationSpec    extends IsolationSpec with InMemory
class InMemoryDeletionSpec     extends DeletionSpec with InMemory
class InMemorySnapshotsSpec    extends SnapshotsSpec with InMemory
