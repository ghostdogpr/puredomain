package crucible.runtime.internal

import crucible.View
import crucible.runtime.{Formats, Store}
import crucible.runtime.Formats.convert
import crucible.runtime.Store.*

/**
  * Reads and folds the values of `view`.
  */
final private[runtime] class ViewValues[V, K, A](formats: Formats.View[V, K, A], store: Store { type Stored = V }) {
  val view: View[K, A] = formats.view

  def name: String = formats.name

  def read(key: K): A = {
    val stored = convert(keyOf(key))
    val kept   = store.get(Set(stored))
    convert(kept.get(stored).map(v => formats.value.decode(v.value))).getOrElse(view.initial)
  }

  /**
    * Folds the events of `taken`, which make `changes`. If another runtime changes one of the values meanwhile, the events are
    * released.
    */
  def fold(taken: Claim[V], changes: Vector[(K, A -> A)]): Unit = {
    val keyed  = convert(changes.map((key, change) => (keyOf(key), change)))
    val kept   = store.get(keyed.map(_._1).toSet)
    val values = convert(kept.view.mapValues(v => formats.value.decode(v.value)).toMap)
    val folded = keyed.foldLeft(values) { case (values, (key, change)) => values.updated(key, change(values.getOrElse(key, view.initial))) }
    val put    = convert(folded.view.mapValues(formats.value.encode).toMap)
    val expect = put.map((key, _) => key -> kept.get(key).fold(0L)(_.version))
    Work.finish(store, Finish.Remove(taken, taken.entries.size), Values(expect = expect, put = put))
  }

  private def keyOf(key: K): Key[V] = Key(List("view", name), formats.key.encode(key))
}
