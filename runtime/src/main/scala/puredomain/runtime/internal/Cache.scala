package puredomain.runtime.internal

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

import scala.concurrent.duration.*

// Other runtimes can change cached instances. Decisions must still be validated against the store.
final private[runtime] class Cache[K, S] {
  import Cache.*

  private val entries = new ConcurrentHashMap[K, Entry[S]]
  private val swept   = new AtomicLong(System.nanoTime())

  // New instances must read the current list of views being filled before their first write.
  def get(key: K): Option[Instance[S]] =
    Option(entries.get(key)).filter(System.nanoTime() - _.usedAt <= Keep.toNanos).map(_.instance).filterNot(_.isNew)

  // Version 0 may come from an application table that can still change independently.
  def put(key: K, instance: Instance[S]): Instance[S] = {
    val now  = System.nanoTime()
    if (instance.version > 0)
      entries.merge(
        key,
        Entry(instance, now),
        (old, next) => if (old.instance.version > next.instance.version) old else next
      ): Unit
    val last = swept.get
    if (now - last > Keep.toNanos && swept.compareAndSet(last, now)) entries.values.removeIf(e => now - e.usedAt > Keep.toNanos): Unit
    instance
  }
}

private[runtime] object Cache {

  private val Keep = 1.minute

  // `events` counts events since the last snapshot. A state found only in an application table has a guard version
  // but no rank.
  final case class Instance[+S](
    version: Long,
    state: S,
    events: Int = 0,
    isNew: Boolean = false,
    rank: Option[String] = None,
    guard: Long = 0L
  )

  final private case class Entry[+S](instance: Instance[S], usedAt: Long)
}
