package app

import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.duration.DurationInt

import crucible.runtime.Store
import crucible.runtime.Store.{Change, Key, Wake}

class InMemoryStoreSpec extends StoreSpec with InMemory {
  test("a key is taken while others are written all the time, even when many keys wait") {
    val store   = Store.inMemory()
    val end     = new AtomicBoolean(false)
    (1 to 100000).foreach(n => store.write(Map(Key("1", n.toString) -> Change(wake = Some(Wake.Set(Some(1.hour)))))): Unit)
    store.write(Map(Key("1", "0") -> Change(wake = Some(Wake.Start)))): Unit
    val writing = Thread.ofPlatform().start(() => while (!end.get) store.write(Map(Key("2", "1") -> Change(put = Some("1")))): Unit)
    val taking  = Thread.ofPlatform().start(() => store.take(Set("1"), 1.minute): Unit)
    taking.join(10000)
    end.set(true)
    writing.join()
    assert(!taking.isAlive)
  }
}

class InMemoryConcurrencySpec extends ConcurrencySpec with InMemory
class InMemoryBackgroundSpec  extends BackgroundSpec with InMemory
class InMemoryRebuildSpec     extends RebuildSpec with InMemory
class InMemoryPoliciesSpec    extends PoliciesSpec with InMemory
class InMemorySendingSpec     extends SendingSpec with InMemory
class InMemoryIsolationSpec   extends IsolationSpec with InMemory
