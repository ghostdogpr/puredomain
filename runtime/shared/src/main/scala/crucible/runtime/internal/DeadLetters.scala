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
    useStore(store)(_.get(keys.map(_._2).toSet)).flatMap { values =>
      runCodec(keys.flatMap { (policy, key) =>
        values.get(key).toList.flatMap(kept => decodedLetters(kept.value)).map { l =>
          DeadLetter(l.id, policy, l.aggregate, l.shownId, l.shownEvent, l.error, l.attempts)
        }
      })
    }
  }

  /**
    * Adds `letter` to those of `policy` in the batch that writes `queues`, and returns whether it was written. The letters of
    * a policy are one value, so it writes again when the letters changed meanwhile. A write that conflicts while they didn't
    * conflicts because of `queues` or of another write at the same time, and isn't written again.
    */
  def add(policy: String, letter: Letter[V], queues: Queues[V]): CIO[Boolean] =
    of(policy).flatMap { kept =>
      runCodec(encodedLetters(kept.letters :+ letter)).flatMap { all =>
        useStore(store)(_.write(Batch(Values(expect = Map(kept.key -> kept.version), put = Map(kept.key -> all)), queues = queues))).flatMap {
          case Result.Done => CIO.value(true)
          case _           => of(policy).flatMap(now => if (now.version != kept.version) add(policy, letter, queues) else CIO.value(false))
        }
      }
    }

  /**
    * Removes `letter` and queues its event again for its policy, with a new budget of retries. It returns whether `letter`
    * was there.
    */
  def replay(letter: DeadLetter): CIO[Boolean] =
    remove(letter)(found =>
      Queues(add =
        Vector(Entries(Jobs.queue(letter.policy, found.aggregate), found.instance, Vector(Jobs.jobEntry(store, found.job, 0, found.event))))
      )
    )

  /**
    * Removes `letter`, and returns whether it was there.
    */
  def drop(letter: DeadLetter): CIO[Boolean] = remove(letter)(_ => Queues[V]())

  private def remove(letter: DeadLetter)(queues: Letter[V] => Queues[V]): CIO[Boolean] =
    of(letter.policy).flatMap { kept =>
      kept.letters.find(_.id == letter.id) match {
        case None        => CIO.value(false)
        case Some(found) =>
          runCodec(encodedLetters(kept.letters.filterNot(_ eq found))).flatMap { left =>
            useStore(store)(_.write(Batch(Values(expect = Map(kept.key -> kept.version), put = Map(kept.key -> left)), queues = queues(found))))
              .flatMap {
                case Result.Done => CIO.value(true)
                case _           => remove(letter)(queues)
              }
          }
      }
    }

  private def key(policy: String): Key[V] = Key(List("dead letters", policy), store.records.encode(Record(Nil, Nil)))

  private def of(policy: String): CIO[Kept[V]] =
    runCodec(key(policy)).flatMap { key =>
      useStore(store)(_.get(Set(key))).flatMap { values =>
        runCodec(values.get(key).fold(Kept(key, 0L, Vector.empty[Letter[V]]))(kept => Kept(key, kept.version, decodedLetters(kept.value))))
      }
    }

  private def decodedLetters(kept: V): Vector[Letter[V]] = store.records.decode(kept).values.map(l => letter(store.records.decode(l))).toVector

  private def encodedLetters(letters: Vector[Letter[V]]): V = store.records.encode(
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
