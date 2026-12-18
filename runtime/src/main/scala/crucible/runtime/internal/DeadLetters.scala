package crucible.runtime.internal

import crucible.runtime.{DeadLetter, Store}
import crucible.runtime.Formats.convert
import crucible.runtime.Store.*

/**
  * The dead letters of `policies`: one value for each, which lists its letters.
  */
final private[runtime] class DeadLetters[V](store: Store { type Stored = V }, policies: List[String]) {
  import DeadLetters.*

  private val records = store.records

  /**
    * The letters of every policy.
    */
  def all: List[DeadLetter] = {
    val keys   = convert(policies.map(policy => (policy, key(policy))))
    val values = store.get(keys.map(_._2).toSet)
    convert(keys.flatMap((policy, key) => values.get(key).toList.flatMap(kept => decodedLetters(policy, kept.value)).map(_.shown)))
  }

  /**
    * Adds `letter` to those of its policy in the batch that does `finish`. The letters of a policy are one value, so it writes
    * again when the letters changed meanwhile. A write that conflicts while they didn't conflicts because of `finish` or of
    * another write at the same time, and releases the claim of `finish` instead.
    */
  def add(letter: Letter[V], finish: Finish[V]): Unit = {
    val kept = of(letter.shown.policy)
    save(kept, kept.letters :+ letter, Queues(finish = Some(finish))) match {
      case Result.Done                                          => ()
      case _ if of(letter.shown.policy).version != kept.version => add(letter, finish)
      case _                                                    => Work.release(store, finish.claim)
    }
  }

  /**
    * Removes `letter` and queues its event again for its policy, with a new budget of retries. It returns whether `letter`
    * was there.
    */
  def replay(letter: DeadLetter): Boolean =
    remove(letter) { found =>
      val job = convert(Jobs.jobEntry(store, found.job, 0, found.event))
      Queues(add = Vector(Entries(Jobs.queue(letter.policy, found.shown.aggregate), found.instance, Vector(job))))
    }

  /**
    * Removes `letter`, and returns whether it was there.
    */
  def drop(letter: DeadLetter): Boolean = remove(letter)(_ => Queues[V]())

  private def remove(letter: DeadLetter)(queues: Letter[V] => Queues[V]): Boolean = {
    val kept = of(letter.policy)
    kept.letters.find(_.shown.id == letter.id) match {
      case None        => false
      case Some(found) =>
        save(kept, kept.letters.filterNot(_ eq found), queues(found)) match {
          case Result.Done => true
          case _           => remove(letter)(queues)
        }
    }
  }

  private def key(policy: String): Key[V] = Key(List("dead letters", policy), records.encode(Record(Nil, Nil)))

  private def of(policy: String): Kept[V] = {
    val key    = convert(this.key(policy))
    val values = store.get(Set(key))
    convert(values.get(key).fold(Kept(key, 0L, Vector.empty[Letter[V]]))(kept => Kept(key, kept.version, decodedLetters(policy, kept.value))))
  }

  private def decodedLetters(policy: String, kept: V): Vector[Letter[V]] =
    records.decode(kept).values.map(l => letter(policy, records.decode(l))).toVector

  // Writes `letters` instead of those of `kept`, with `queues`, unless they changed since.
  private def save(kept: Kept[V], letters: Vector[Letter[V]], queues: Queues[V]): Result[V] = {
    val all = convert(records.encode(Record(Nil, letters.toList.map(encodedLetter))))
    store.write(Batch(Values(expect = Map(kept.key -> kept.version), put = Map(kept.key -> all)), queues = queues))
  }

  private def encodedLetter(letter: Letter[V]): V = {
    val shown = letter.shown
    val names = List(shown.id, letter.job, shown.aggregate, shown.instance, shown.event, shown.error, shown.attempts.toString)
    records.encode(Record(names, List(letter.instance, letter.event)))
  }

  private def letter(policy: String, record: Record[V]): Letter[V] = record match {
    case Record(List(id, job, aggregate, shownId, shownEvent, error, attempts), List(instance, event)) =>
      Letter(DeadLetter(id, policy, aggregate, shownId, shownEvent, error, attempts.toInt), job, instance, event)
    case other                                                                                         => throw new IllegalArgumentException(s"$other isn't a dead letter.")
  }
}

private[runtime] object DeadLetters {

  /**
    * A dead letter as it is kept, with what its job needs to run again.
    */
  final case class Letter[+V](shown: DeadLetter, job: String, instance: V, event: V)

  final private case class Kept[V](key: Key[V], version: Long, letters: Vector[Letter[V]])
}
