package crucible.runtime.internal

import crucible.View
import crucible.runtime.{Formats, Store}
import crucible.runtime.Formats.convert
import crucible.runtime.Store.*

/**
  * Reads and folds the values of `view`. Each key has its own partition, with its value and the version of each instance whose
  * events it has folded, so that events that are delivered again are skipped.
  */
final private[runtime] class ViewValues[V, K, A](formats: Formats.View[V, K, A], store: Store { type Stored = V }, background: Background) {
  val view: View[K, A] = formats.view

  private val value: Key[V] = Key(List("value"))

  def name: String = formats.name

  def read(key: K): A = valueIn(store.get(partitionOf(key), Set(value)))

  /**
    * Folds `changes`, each by an event of the command that left `source` with the version `version`, in the order of these
    * versions, and returns whether every key has them. It stops at the first key that another runtime changes meanwhile.
    */
  def fold(source: Partition[V], changes: Vector[(version: Long, key: K, change: A -> A)]): Boolean = {
    val version = Key(List("version", source.name), Some(source.id))
    changes.groupBy(c => partitionOf(c.key)).forall { (partition, changes) =>
      // The store may have swallowed the interruption of `close` at the key before.
      background.proceed()
      val kept = store.get(partition, Set(value, version))
      val last = convert(kept.get(version).fold(0L)(v => decodeVersion(v.value)))
      val next = changes.filter(_.version > last)
      next.lastOption.forall { latest =>
        val result = next.foldLeft(valueIn(kept))((value, c) => c.change(value))
        val put    = convert(Map(value -> formats.value.encode(result), version -> encodeVersion(latest.version)))
        // Each fold writes the value, so its version also tells whether another runtime folded the same events.
        store.write(partition, Batch(expect = Map(value -> kept.get(value).fold(0L)(_.version)), put = put))
      }
    }
  }

  private def partitionOf(key: K): Partition[V] = convert(Partition(s"view/$name", formats.key.encode(key)))

  private def valueIn(kept: Map[Key[V], Versioned[V]]): A = convert(kept.get(value).map(v => formats.value.decode(v.value))).getOrElse(view.initial)

  private def encodeVersion(version: Long): V = store.records.encode(Record(List(version.toString), Nil))

  private def decodeVersion(kept: V): Long = store.records.decode(kept) match {
    case Record(List(version), Nil) => version.toLong
    case other                      => throw new IllegalArgumentException(s"$other isn't a version.")
  }
}
