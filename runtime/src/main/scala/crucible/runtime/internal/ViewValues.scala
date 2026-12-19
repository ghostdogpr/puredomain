package crucible.runtime.internal

import crucible.View
import crucible.runtime.{Formats, Store}
import crucible.runtime.Store.*

/**
  * Reads and folds the values of `view`. Each key has its own partition, with its value and, for each instance, the position of the
  * last entry that it has folded, so that events that are delivered again are skipped.
  */
final private[runtime] class ViewValues[K, A](formats: Formats.View[K, A], store: Store, background: Background, leases: Leases) {
  val view: View[K, A] = formats.view

  private val value: Key = Records.key("value")

  def name: String = formats.name

  def read(key: K): A = valueIn(store.get(partitionOf(key), Set(value)))

  /**
    * Folds `changes`, each by an event of the entry of `source` at `position`, in the order of these positions, and returns
    * whether every key has them. It stops at the first key that another runtime changes meanwhile.
    */
  def fold(source: Partition, changes: Vector[(position: Long, key: K, change: A -> A)]): Boolean = {
    val position = Records.key("position", source.name, source.id)
    changes.groupBy(c => partitionOf(c.key)).forall { (partition, changes) =>
      // The store may have swallowed the interruption of `close` at the key before.
      background.proceed()
      // A fold can change many keys, and the steps renew no lease meanwhile.
      leases.renew(): Unit
      val current = store.get(partition, Set(value, position))
      val last    = current.get(position).fold(0L)(v => Records.position.decode(v.text))
      val next    = changes.filter(_.position > last)
      next.lastOption.forall { latest =>
        val result = next.foldLeft(valueIn(current))((value, c) => c.change(value))
        val put    = Map(value -> formats.value.encode(result), position -> Records.position.encode(latest.position))
        // Each fold writes the value, so its version also tells whether another runtime folded the same events.
        store.write(partition, Batch(expect = Map(value -> current.get(value).fold(0L)(_.version)), put = put))
      }
    }
  }

  private def partitionOf(key: K): Partition = Partition(s"view/$name", formats.key.encode(key))

  private def valueIn(current: Map[Key, Value]): A = current.get(value).fold(view.initial)(v => formats.value.decode(v.text))
}
