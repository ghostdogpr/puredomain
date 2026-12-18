package crucible.runtime.internal

import crucible.View
import crucible.runtime.{Formats, Store}
import crucible.runtime.Store.*

/**
  * Reads and folds the values of `view`. Each key has its own partition, with its value and the version of each instance whose
  * events it has folded, so that events that are delivered again are skipped.
  */
final private[runtime] class ViewValues[K, A](formats: Formats.View[K, A], store: Store, background: Background) {
  val view: View[K, A] = formats.view

  private val value: Key = Key(List("value"))

  def name: String = formats.name

  def read(key: K): A = valueIn(store.get(partitionOf(key), Set(value)))

  /**
    * Folds `changes`, each by an event of the command that left `source` with the version `version`, in the order of these
    * versions, and returns whether every key has them. It stops at the first key that another runtime changes meanwhile.
    */
  def fold(source: Partition, changes: Vector[(version: Long, key: K, change: A -> A)]): Boolean = {
    val version = Key(List("version", source.name, source.id))
    changes.groupBy(c => partitionOf(c.key)).forall { (partition, changes) =>
      // The store may have swallowed the interruption of `close` at the key before.
      background.proceed()
      val kept = store.get(partition, Set(value, version))
      val last = kept.get(version).fold(0L)(v => Records.version.decode(v.value))
      val next = changes.filter(_.version > last)
      next.lastOption.forall { latest =>
        val result = next.foldLeft(valueIn(kept))((value, c) => c.change(value))
        val put    = Map(value -> formats.value.encode(result), version -> Records.version.encode(latest.version))
        // Each fold writes the value, so its version also tells whether another runtime folded the same events.
        store.write(partition, Batch(expect = Map(value -> kept.get(value).fold(0L)(_.version)), put = put))
      }
    }
  }

  private def partitionOf(key: K): Partition = Partition(s"view/$name", formats.key.encode(key))

  private def valueIn(kept: Map[Key, Versioned]): A = kept.get(value).fold(view.initial)(v => formats.value.decode(v.value))
}
