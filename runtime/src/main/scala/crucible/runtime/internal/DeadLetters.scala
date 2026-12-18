package crucible.runtime.internal

import scala.annotation.tailrec

import crucible.runtime.{DeadLetter, Store}
import crucible.runtime.Formats.convert
import crucible.runtime.Store.*

/**
  * The dead letters of `policies`. Those of one instance for one policy are one value in the partition of the instance.
  */
final private[runtime] class DeadLetters[V](store: Store { type Stored = V }, policies: List[String]) {
  import DeadLetters.*

  private val records = store.records

  def all: List[DeadLetter] = policies.flatMap(policy => lettersOf(policy).flatMap((_, kept) => kept.value.map(_.shown)))

  /**
    * Adds `letter` in the batch that removes its job, the first entry of `claim`, again if the letters that it is added to
    * changed meanwhile. Any other conflict releases `claim`.
    */
  def add(letter: Letter[V], claim: Claim[V]): Unit = {
    val (policy, partition) = (letter.shown.policy, claim.partition)
    def read()              = store.get(partition, Set(key(policy))).get(key(policy)).fold(Versioned(0L, Vector.empty[Letter[V]]))(decodeLetters(policy, _))

    @tailrec def addTo(kept: Versioned[Vector[Letter[V]]]): Unit =
      if (!store.write(partition, replacement(policy, kept.version, kept.value :+ letter).copy(finish = Some(Finish.Remove(claim, 1))))) {
        val current = read()
        if (current.version != kept.version) addTo(current) else Work.release(store, claim)
      }
    addTo(read())
  }

  /**
    * Removes `letter` and queues its event again for its policy, with a new budget of retries. It returns whether `letter`
    * was there.
    */
  def replay(letter: DeadLetter): Boolean =
    remove(letter) { found =>
      val job = convert(Jobs.jobEntry(store, found.job, 0, found.event))
      Vector(Entries(Jobs.queue(letter.policy, found.shown.aggregate), Vector(job)))
    }

  def drop(letter: DeadLetter): Boolean = remove(letter)(_ => Vector.empty)

  @tailrec private def remove(letter: DeadLetter)(jobs: Letter[V] => Vector[Entries[V]]): Boolean =
    lettersOf(letter.policy).iterator
      .flatMap((partition, kept) => kept.value.find(_.shown.id == letter.id).map((partition, kept, _)))
      .nextOption() match {
      case None                           => false
      case Some((partition, kept, found)) =>
        val batch = replacement(letter.policy, kept.version, kept.value.filterNot(_ eq found)).copy(add = jobs(found))
        store.write(partition, batch) || remove(letter)(jobs)
    }

  private def key(policy: String): Key[V] = Key(List("dead letters", policy))

  private def lettersOf(policy: String): List[(Partition[V], Versioned[Vector[Letter[V]]])] =
    store.list(key(policy)).toList.map((partition, kept) => (partition, decodeLetters(policy, kept)))

  private def decodeLetters(policy: String, kept: Versioned[V]): Versioned[Vector[Letter[V]]] =
    Versioned(kept.version, convert(records.decode(kept.value).values.map(l => letter(policy, records.decode(l))).toVector))

  private def replacement(policy: String, version: Long, letters: Vector[Letter[V]]): Batch[V] =
    Batch(expect = Map(key(policy) -> version), put = Map(key(policy) -> convert(records.encode(Record(Nil, letters.toList.map(encodeLetter))))))

  private def encodeLetter(letter: Letter[V]): V = {
    val shown = letter.shown
    val names = List(shown.id, letter.job, shown.aggregate, shown.instance, shown.event, shown.error, shown.attempts.toString)
    records.encode(Record(names, List(letter.event)))
  }

  private def letter(policy: String, record: Record[V]): Letter[V] = record match {
    case Record(List(id, job, aggregate, shownId, shownEvent, error, attempts), List(event)) =>
      Letter(DeadLetter(id, policy, aggregate, shownId, shownEvent, error, attempts.toInt), job, event)
    case other                                                                               => throw new IllegalArgumentException(s"$other isn't a dead letter.")
  }
}

private[runtime] object DeadLetters {

  /**
    * A dead letter as it is kept, with what its job needs to run again.
    */
  final case class Letter[+V](shown: DeadLetter, job: String, event: V)
}
