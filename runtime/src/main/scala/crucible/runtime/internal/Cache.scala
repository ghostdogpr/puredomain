package crucible.runtime.internal

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

import scala.concurrent.duration.*

/**
  * The instances that a runtime used lately, each with its version. Another runtime may have changed one since, so what is
  * decided on it is checked against the store.
  */
final private[runtime] class Cache[K, S] {
  import Cache.*

  private val entries = new ConcurrentHashMap[K, Entry[S]]
  private val swept   = new AtomicLong(System.nanoTime())

  def get(key: K): Option[Snapshot[S]] = Option(entries.get(key)).map(_.snapshot)

  /**
    * Keeps `snapshot`, unless a newer one was kept meanwhile, and returns it.
    */
  def put(key: K, snapshot: Snapshot[S]): Snapshot[S] = {
    val now  = System.nanoTime()
    entries.merge(key, Entry(snapshot, now), (old, next) => if (old.snapshot.version > next.snapshot.version) old.copy(usedAt = now) else next): Unit
    val last = swept.get
    if (now - last > Keep.toNanos && swept.compareAndSet(last, now)) entries.values.removeIf(e => now - e.usedAt > Keep.toNanos): Unit
    snapshot
  }
}

private[runtime] object Cache {

  // How long an instance is cached after its last use.
  private val Keep = 1.minute

  final case class Snapshot[+S](version: Long, state: S)

  final private case class Entry[+S](snapshot: Snapshot[S], usedAt: Long)
}
