package crucible.runtime.internal

import scala.annotation.tailrec

import crucible.runtime.{DeadLetter, Store}
import crucible.runtime.Store.*
import crucible.runtime.internal.Records.Letter

/**
  * The dead letters of `policies`. Those of one instance for one policy are a stream in the partition of the instance, and each
  * policy has a partition that lists the instances which have had some.
  */
final private[runtime] class DeadLetters(store: Store, policies: List[String]) {
  private val instances: Key = Records.key("instances")

  def all: List[DeadLetter] =
    for {
      policy    <- policies
      partition <- store.read(directory(policy), instances, 0L, Int.MaxValue).map(entry => Records.partition.decode(entry.text)).distinct
      entry     <- store.read(partition, stream(policy), 0L, Int.MaxValue)
      letter    <- Records.letters.decode(entry.text)
    } yield letter.deadLetter

  /**
    * Adds `letter` in the batch that completes `turn`, whose entry failed.
    */
  def add(letter: Letter, turn: Task.Turn): Unit = {
    val (policy, partition) = (letter.deadLetter.policy, turn.partition)
    val letters             = stream(policy)
    // Only before the first letter, and before it is added, since a crash between the two must not leave a letter that isn't listed.
    if (store.write(partition, Batch(expect = Map(letters -> 0L))))
      store.write(directory(policy), Batch(append = Map(instances -> Vector(Records.partition.encode(partition))))): Unit
    turn.finish(Task.merge(turn.completion(), Batch(append = Map(letters -> Vector(Records.letters.encode(Vector(letter)))))))
  }

  /**
    * Removes `letter` and gives its event to its policy again, with a new budget of retries. It returns whether `letter` was there.
    */
  def replay(letter: DeadLetter): Boolean =
    remove(letter)(target => Task.delivery(Jobs.taskName(letter.policy, target.deadLetter.aggregate), Vector(Records.job.encode(target.job))))

  def drop(letter: DeadLetter): Boolean = remove(letter)(_ => Batch())

  // It replaces the letters with the others, in one entry even if there are none, so that another removal at the same time conflicts.
  @tailrec private def remove(letter: DeadLetter)(delivery: Letter => Batch): Boolean = {
    val partition         = Records.letterId.decode(letter.id).partition
    val letters           = stream(letter.policy)
    val entries           = store.read(partition, letters, 0L, Int.MaxValue)
    val (targets, others) = entries.flatMap(entry => Records.letters.decode(entry.text)).partition(_.deadLetter.id == letter.id)
    targets.headOption match {
      case Some(target) =>
        val last = entries.lastOption.fold(0L)(_.position)
        val rest = Batch(
          expect = Map(letters -> last),
          append = Map(letters -> Vector(Records.letters.encode(others))),
          trim = Map(letters -> last)
        )
        store.write(partition, Task.merge(rest, delivery(target))) || remove(letter)(delivery)
      case None         => false
    }
  }

  private def directory(policy: String): Partition = Partition("dead letters", Records.policy.encode(policy))

  private def stream(policy: String): Key = Records.key("dead letters", policy)
}
