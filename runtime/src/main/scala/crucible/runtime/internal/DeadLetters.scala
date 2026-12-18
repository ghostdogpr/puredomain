package crucible.runtime.internal

import scala.annotation.tailrec

import crucible.runtime.{DeadLetter, Store}
import crucible.runtime.Store.*
import crucible.runtime.internal.Cache.Snapshot
import crucible.runtime.internal.Records.Letter

/**
  * The dead letters of `policies`. Those of one instance for one policy are one value in the partition of the instance.
  */
final private[runtime] class DeadLetters(store: Store, policies: List[String]) {
  def all: List[DeadLetter] = policies.flatMap(policy => lettersOf(policy).flatMap((_, kept) => kept.state.map(_.shown)))

  /**
    * Adds `letter` in the batch that removes its job, the first entry of `claim`, again if the letters that it is added to
    * changed meanwhile. Any other conflict releases `claim`.
    */
  def add(letter: Letter, claim: Claim): Unit = {
    val (policy, partition) = (letter.shown.policy, claim.partition)
    def read()              = store.get(partition, Set(key(policy))).get(key(policy)).fold(Snapshot(0L, Vector.empty))(decodeLetters)

    @tailrec def addTo(kept: Snapshot[Vector[Letter]]): Unit =
      if (!store.write(partition, replacement(policy, kept.version, kept.state :+ letter).copy(finish = Some(Finish.Remove(claim, 1))))) {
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
    remove(letter)(found => Vector(Entries(Jobs.queue(letter.policy, found.shown.aggregate), Vector(Records.job.encode(found.job)))))

  def drop(letter: DeadLetter): Boolean = remove(letter)(_ => Vector.empty)

  @tailrec private def remove(letter: DeadLetter)(jobs: Letter => Vector[Entries]): Boolean =
    lettersOf(letter.policy).iterator
      .flatMap((partition, kept) => kept.state.find(_.shown.id == letter.id).map((partition, kept, _)))
      .nextOption() match {
      case None                           => false
      case Some((partition, kept, found)) =>
        val batch = replacement(letter.policy, kept.version, kept.state.filterNot(_ eq found)).copy(add = jobs(found))
        store.write(partition, batch) || remove(letter)(jobs)
    }

  private def key(policy: String): Key = Key(List("dead letters", policy))

  private def lettersOf(policy: String): List[(Partition, Snapshot[Vector[Letter]])] =
    store.list(key(policy)).toList.map((partition, kept) => (partition, decodeLetters(kept)))

  private def decodeLetters(kept: Versioned): Snapshot[Vector[Letter]] = Snapshot(kept.version, Records.letters.decode(kept.value))

  private def replacement(policy: String, version: Long, letters: Vector[Letter]): Batch =
    Batch(expect = Map(key(policy) -> version), put = Map(key(policy) -> Records.letters.encode(letters)))
}
