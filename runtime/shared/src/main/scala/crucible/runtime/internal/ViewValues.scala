package crucible.runtime.internal

import kyo.compat.*

import crucible.View
import crucible.runtime.{Formats, Store}
import crucible.runtime.Store.*
import crucible.runtime.internal.Operations.*

/**
  * Reads and folds the values of `view`.
  */
final private[runtime] class ViewValues[V, K, A](formats: Formats.View[V, K, A], store: Store { type Stored = V }) {
  val view: View[K, A] = formats.view

  def name: String = formats.name

  def read(key: K): CIO[A] = runCodec(keyOf(key)).flatMap { key =>
    useStore(store)(_.get(Set(key))).flatMap(kept => runCodec(kept.get(key).map(v => formats.value.decode(v.value)))).flatMap { value =>
      CIO.defer(value.getOrElse(view.initial))
    }
  }

  /**
    * Folds the events of `taken`, which make `changes`. If another runtime changes one of the values meanwhile, the events are
    * released.
    */
  def fold(taken: Claim[V], changes: Vector[(K, A -> A)]): CIO[Unit] =
    runCodec(changes.map((key, change) => (keyOf(key), change))).flatMap { changes =>
      useStore(store)(_.get(changes.map(_._1).toSet)).flatMap { kept =>
        runCodec(kept.view.mapValues(v => formats.value.decode(v.value)).toMap).flatMap { values =>
          CIO
            .defer(changes.foldLeft(values) { case (values, (key, change)) => values.updated(key, change(values.getOrElse(key, view.initial))) })
            .flatMap { folded =>
              runCodec(folded.view.mapValues(formats.value.encode).toMap).flatMap { values =>
                val expect = values.map((key, _) => key -> kept.get(key).fold(0L)(_.version))
                val batch  = Batch(Values(expect = expect, put = values), queues = Queues(finish = Some(Finish.Remove(taken, taken.entries.size))))
                useStore(store)(_.write(batch)).flatMap {
                  case Result.Done => CIO.unit
                  case _           => release(store)(taken)
                }
              }
            }
        }
      }
    }

  private def keyOf(key: K): Key[V] = Key(List("view", name), formats.key.encode(key))
}
