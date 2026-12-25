package puredomain.runtime.internal

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

import scala.concurrent.duration.*

// The instances that a runtime used lately. Another runtime may have changed them since, so a decision on one is always
// checked against the store.
final private[runtime] class Cache[K, S] {
  import Cache.*

  private val entries = new ConcurrentHashMap[K, Entry[S]]
  private val swept   = new AtomicLong(System.nanoTime())

  def get(key: K): Option[Snapshot[S]] = Option(entries.get(key)).map(_.snapshot)

  // Keeps the newest of the two snapshots. It never keeps the version 0, since the state can then come from a table of
  // the application, which can still change it.
  def put(key: K, snapshot: Snapshot[S]): Snapshot[S] = {
    val now  = System.nanoTime()
    if (snapshot.version > 0)
      entries.merge(
        key,
        Entry(snapshot, now),
        (old, next) => if (old.snapshot.version > next.snapshot.version) old.copy(usedAt = now) else next
      ): Unit
    val last = swept.get
    if (now - last > Keep.toNanos && swept.compareAndSet(last, now)) entries.values.removeIf(e => now - e.usedAt > Keep.toNanos): Unit
    snapshot
  }
}

private[runtime] object Cache {

  // How long an instance stays after its last use.
  private val Keep = 1.minute

  final case class Snapshot[+S](version: Long, state: S)

  final private case class Entry[+S](snapshot: Snapshot[S], usedAt: Long)
}
