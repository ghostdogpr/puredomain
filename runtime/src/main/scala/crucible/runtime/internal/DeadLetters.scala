package crucible.runtime.internal

import crucible.runtime.{DeadLetter, Store}
import crucible.runtime.Store.*
import crucible.runtime.internal.Records.Letter

/**
  * The dead letters of `policies`. Each has its own key in the partition of its instance, and each policy has a partition that lists
  * the ids of those that it has had.
  */
final private[runtime] class DeadLetters(store: Store, policies: List[String]) {
  private val ids: Key = Records.key("ids")

  // One read for each instance, however many letters it has had.
  def all: List[DeadLetter] =
    for {
      policy <- policies
      listed  = store.read(directory(policy), ids, 0L, Int.MaxValue).map(_.text)
      values  = listed.groupBy(partitionOf).flatMap((partition, ids) => store.get(partition, ids.map(keyOf).toSet))
      value  <- listed.flatMap(id => values.get(keyOf(id)))
      letter <- Records.letter.decode(value.text)
    } yield letter.deadLetter

  /**
    * Adds `letter` with the changes that complete `turn`, whose entry failed.
    */
  def add(letter: Letter, turn: Task.Turn): Unit = {
    val id = letter.deadLetter.id
    // First, since a crash between the two must not leave a letter that isn't listed.
    store.write(directory(letter.deadLetter.policy), Map(ids -> Change(append = Vector(id)))): Unit
    turn.finish(others = Map(keyOf(id) -> Change(put = Some(Records.letter.encode(Some(letter))))))
  }

  /**
    * Removes `letter` and gives its event to `task`, that of its policy, again, with a new budget of retries. It returns whether
    * `letter` was there.
    */
  def replay(letter: DeadLetter, task: Task): Boolean = remove(letter)(kept => task.delivery(Vector(Records.job.encode(kept.job))))

  def drop(letter: DeadLetter): Boolean = remove(letter)(_ => Map.empty)

  // Nothing else changes a letter, so the write only conflicts when it was removed meanwhile.
  private def remove(letter: DeadLetter)(delivery: Letter => Map[Key, Change]): Boolean =
    find(letter.id).exists { (version, kept) =>
      val removal = Change(expect = Some(version), put = Some(Records.letter.encode(None)))
      store.write(partitionOf(letter.id), delivery(kept) + (keyOf(letter.id) -> removal))
    }

  private def find(id: String): Option[(Long, Letter)] =
    store.get(partitionOf(id), Set(keyOf(id))).get(keyOf(id)).flatMap(value => Records.letter.decode(value.text).map((value.version, _)))

  private def directory(policy: String): Partition = Partition("dead letters", Records.key(policy))

  private def partitionOf(id: String): Partition = Records.letterId.decode(id).partition

  private def keyOf(id: String): Key = Records.key("dead letter", id)
}
