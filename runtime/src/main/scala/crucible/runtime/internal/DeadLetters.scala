package crucible.runtime.internal

import crucible.runtime.{DeadLetter, Store}
import crucible.runtime.Store.*
import crucible.runtime.internal.Records.Letter

/**
  * The dead letters of `policies`. Each has its own key, and each policy has a stream of the ids of those that it has had.
  */
final private[runtime] class DeadLetters(store: Store, policies: List[String]) {

  // Two reads for each policy, however many letters it has had.
  def all: List[DeadLetter] =
    for {
      policy <- policies
      keys    = store.read(idsOf(policy), 0L, Int.MaxValue).map(entry => keyOf(entry.text))
      values  = store.get(keys.toSet)
      key    <- keys
      letter <- letterIn(values.get(key))
    } yield letter.deadLetter

  /**
    * Adds `letter` with the changes that complete `turn`, whose entry failed.
    */
  def add(letter: Letter, turn: Task.Turn): Unit = {
    val id = Records.name(letter.deadLetter.id)
    turn.finish(others =
      Map(
        idsOf(letter.deadLetter.policy) -> Change(append = Vector(id)),
        keyOf(id)                       -> Change(put = Some(Records.letter.encode(Some(letter))))
      )
    ): Unit
  }

  /**
    * Removes `letter` and gives its event to the one of `tasks` that failed to handle it, with a new budget of retries. It returns whether
    * `letter` and this task were there.
    */
  def replay(letter: DeadLetter, tasks: Map[String, Task]): Boolean =
    remove(letter)(kept => tasks.get(kept.task.name).map(_.delivery(kept.task.id, Vector(Records.job.encode(kept.job)))))

  def drop(letter: DeadLetter): Boolean = remove(letter)(_ => Some(Map.empty))

  // Nothing else changes a letter, so the write only conflicts when it was removed meanwhile.
  private def remove(letter: DeadLetter)(others: Letter => Option[Map[Key, Change]]): Boolean = {
    val key = keyOf(Records.name(letter.id))
    store.get(Set(key)).get(key).exists { value =>
      letterIn(Some(value)).flatMap(others).exists { others =>
        store.write(others + (key -> Change(expect = Some(value.version), put = Some(Records.letter.encode(None)))))
      }
    }
  }

  private def letterIn(value: Option[Value]): Option[Letter] = value.flatMap(_.text).flatMap(Records.letter.decode)

  private def idsOf(policy: String): Key = Key(Records.name("dead letter ids"), Records.name(policy))

  private def keyOf(id: String): Key = Key(Records.name("dead letter"), id)
}
