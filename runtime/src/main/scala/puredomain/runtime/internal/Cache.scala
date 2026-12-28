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

  // Without the new instances, so that the runtime reads which views are being filled before it creates one.
  def get(key: K): Option[Instance[S]] =
    Option(entries.get(key)).filter(System.nanoTime() - _.usedAt <= Keep.toNanos).map(_.instance).filterNot(_.isNew)

  // Keeps the newest of the two states. It never keeps the version 0, since the state can then come from a table of
  // the application, which can still change it.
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

  // How long an instance stays after its last use.
  private val Keep = 1.minute

  // `events` counts those since the last snapshot. `isNew` tells that no state is saved. `rank` is that of a saved state,
  // unless it only comes from a table of the application. `guard` is then the version of the guard of the instance.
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
