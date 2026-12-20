package app

import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.duration.DurationInt

import crucible.runtime.Store
import crucible.runtime.Store.{Change, Key, Partition, Wake}

class InMemoryStoreSpec extends StoreSpec with InMemory {
  test("a key is taken while others are written all the time, even when many keys wait") {
    val store      = Store.inMemory()
    val (key, end) = (Key("1"), new AtomicBoolean(false))
    (1 to 100000).foreach(n => store.write(Partition("later", n.toString), Map(key -> Change(wake = Some(Wake.Set(Some(1.hour)))))): Unit)
    store.write(Partition("now", "1"), Map(key -> Change(wake = Some(Wake.Start)))): Unit
    val writing    = Thread.ofPlatform().start(() => while (!end.get) store.write(Partition("busy", "1"), Map(key -> Change(put = Some("1")))): Unit)
    val taking     = Thread.ofPlatform().start(() => store.take(Set(key), 1.minute): Unit)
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
