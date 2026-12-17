package crucible.runtime.internal

import kyo.compat.*

import crucible.runtime.{DeadLetter, Store}
import crucible.runtime.Store.*
import crucible.runtime.internal.Operations.*

/**
  * The dead letters of `policies`: one value for each, which lists its letters.
  */
final private[runtime] class DeadLetters[V](store: Store { type Stored = V }, policies: List[String]) {
  import DeadLetters.*

  /**
    * The letters of every policy.
    */
  def all: CIO[List[DeadLetter]] = runCodec(policies.map(policy => (policy, key(policy)))).flatMap { keys =>
    stored(store)(_.get(keys.map(_._2).toSet)).flatMap { values =>
      runCodec(keys.flatMap { (policy, key) =>
        values.get(key).toList.flatMap(kept => decoded(kept.value)).map { l =>
          new DeadLetter(policy, l.aggregate, l.shownId, l.shownEvent, l.error, l.attempts)(l.id)
        }
      })
    }
  }

  /**
    * What a batch writes to add `letter` to those of `policy`.
    */
  def adding(policy: String, letter: Letter[V]): CIO[Values[V]] =
    of(policy).flatMap(kept => runCodec(Values(expect = Map(kept.key -> kept.version), put = Map(kept.key -> encoded(kept.letters :+ letter)))))

  /**
    * Removes `letter` and queues its event again for its policy, with a new budget of retries. It returns whether `letter`
    * was there.
    */
  def replay(letter: DeadLetter): CIO[Boolean] =
    removed(letter)(found =>
      Queues(add = Vector(Entries(Jobs.queue(letter.policy, found.aggregate), found.instance, Vector(Jobs.queued(store, found.job, found.event)))))
    )

  /**
    * Removes `letter`, and returns whether it was there.
    */
  def drop(letter: DeadLetter): CIO[Boolean] = removed(letter)(_ => Queues[V]())

  private def removed(letter: DeadLetter)(queues: Letter[V] => Queues[V]): CIO[Boolean] =
    of(letter.policy).flatMap { kept =>
      kept.letters.find(_.id == letter.letter) match {
        case None        => CIO.value(false)
        case Some(found) =>
          runCodec(encoded(kept.letters.filterNot(_ eq found))).flatMap { left =>
            stored(store)(_.write(Batch(Values(expect = Map(kept.key -> kept.version), put = Map(kept.key -> left)), queues = queues(found))))
              .flatMap {
                case Result.Done => CIO.value(true)
                case _           => removed(letter)(queues)
              }
          }
      }
    }

  private def key(policy: String): Key[V] = Key(List("dead letters", policy), store.records.encode(Record(Nil, Nil)))

  private def of(policy: String): CIO[Kept[V]] =
    runCodec(key(policy)).flatMap { key =>
      stored(store)(_.get(Set(key))).flatMap { values =>
        runCodec(values.get(key).fold(Kept(key, 0L, Vector.empty[Letter[V]]))(kept => Kept(key, kept.version, decoded(kept.value))))
      }
    }

  private def decoded(kept: V): Vector[Letter[V]] = store.records.decode(kept).values.map(l => letter(store.records.decode(l))).toVector

  private def encoded(letters: Vector[Letter[V]]): V = store.records.encode(
    Record(
      Nil,
      letters.toList.map { l =>
        store.records.encode(Record(List(l.id, l.job, l.aggregate, l.shownId, l.shownEvent, l.error, l.attempts.toString), List(l.instance, l.event)))
      }
    )
  )

  private def letter(record: Record[V]): Letter[V] = record match {
    case Record(List(id, job, aggregate, shownId, shownEvent, error, attempts), List(instance, event)) =>
      Letter(id, job, aggregate, instance, event, shownId, shownEvent, error, attempts.toInt)
    case other                                                                                         => throw new IllegalArgumentException(s"$other isn't a dead letter.")
  }
}

private[runtime] object DeadLetters {

  /**
    * A dead letter as it is kept.
    */
  final case class Letter[+V](
    id: String,
    job: String,
    aggregate: String,
    instance: V,
    event: V,
    shownId: String,
    shownEvent: String,
    error: String,
    attempts: Int
  )

  final private case class Kept[V](key: Key[V], version: Long, letters: Vector[Letter[V]])
}
