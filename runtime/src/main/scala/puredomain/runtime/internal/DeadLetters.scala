package puredomain.runtime.internal

import puredomain.runtime.{DeadLetter, Store}
import puredomain.runtime.Store.*
import puredomain.runtime.internal.Records.Letter

// Each dead letter has its own key, and each policy has a stream with the ids of all those that it ever had.
final private[runtime] class DeadLetters(store: Store, policies: List[String], clock: () -> Long) {

  // It reads twice for each policy, however many letters there are.
  def all: List[DeadLetter] =
    for {
      policy <- policies
      keys    = store.read(idsOf(policy), 0L, Int.MaxValue).map(entry => keyOf(entry.text))
      values  = store.get(keys.toSet)
      key    <- keys
      letter <- letterIn(values.get(key))
    } yield letter.deadLetter

  // Completes `turn` in the same write, so that the failed event is either still to handle or a dead letter.
  def add(letter: Letter, turn: Task.Turn): Unit = {
    val id = Records.name(letter.deadLetter.id)
    turn.finish(others =
      Map(
        idsOf(letter.deadLetter.policy) -> Change(append = Vector(id)),
        keyOf(id)                       -> Change(put = Some(Records.letter.encode(Some(letter))))
      )
    ): Unit
  }

  def replay(letter: DeadLetter, tasks: Map[String, Task]): Boolean =
    remove(letter) { (kept, removal) =>
      val job = kept.job.copy(time = clock())
      tasks.get(kept.task.name).exists(task => store.write(removal ++ task.delivery(kept.task.id, Vector(Records.job.encode(job)))))
    }

  def drop(letter: DeadLetter): Boolean = remove(letter) { (kept, removal) =>
    store.write(removal, remove = Some(Records.receiptsOf(kept.job)))
  }

  // A letter only changes when it is removed, so a conflict means that another call has just removed it.
  private def remove(letter: DeadLetter)(write: (Letter, Map[Key, Change]) => Boolean): Boolean = {
    val key = keyOf(Records.name(letter.id))
    store.get(Set(key)).get(key).exists { value =>
      letterIn(Some(value)).exists(write(_, Map(key -> Change(expect = Some(value.version), put = Some(Records.letter.encode(None))))))
    }
  }

  private def letterIn(value: Option[Value]): Option[Letter] = value.flatMap(_.text).flatMap(Records.letter.decode)

  private def idsOf(policy: String): Key = Key(Records.name("dead letter ids"), Records.name(policy))

  private def keyOf(id: String): Key = Key(Records.name("dead letter"), id)
}
