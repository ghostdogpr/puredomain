package puredomain.runtime.internal

import scala.annotation.tailrec

import puredomain.runtime.{DeadLetter, Store}
import puredomain.runtime.Store.Key
import puredomain.runtime.internal.Records.{Job, Letter}

// Each policy has a group with its dead letters, in the order in which it gave up.
final private[runtime] class DeadLetters(store: Store, policies: List[String], clock: () -> Long) {

  def all: List[DeadLetter] = policies.flatMap(letters).map(_.letter.deadLetter)

  def of(aggregate: String, id: String): List[(letter: Letter, removal: Write)] =
    policies.flatMap(letters).filter(entry => entry.letter.deadLetter.aggregate == aggregate && entry.letter.id == id)

  private def letters(policy: String): List[(letter: Letter, removal: Write)] =
    store.list(Keys.letters(policy), None, isReversed = false, Int.MaxValue).toList.map { (id, row) =>
      (Records.letter.decode(row.text), removal(Key(Keys.letters(policy), id), row.version))
    }

  // Completes `turn` in the same write, so that the failed event is either still to handle or a dead letter.
  def add(letter: Letter, turn: Task.Turn): Unit =
    turn.finish(others = Write(put = Map(keyOf(letter.deadLetter) -> Records.letter.encode(letter)))): Unit

  def outcomesOf(job: Job): Set[Key] = {
    val group = Keys.outcomesOf(job.id)
    store.list(group, None, isReversed = false, Int.MaxValue).map((id, _) => Key(group, id)).toSet
  }

  def replay(letter: DeadLetter, tasks: Map[String, Task]): Boolean = remove(letter) { kept =>
    tasks.get(kept.task).map(_.replay(store, kept.id, Records.job.encode(kept.job.copy(time = clock(), isReplay = true))))
  }

  def drop(letter: DeadLetter): Boolean = remove(letter)(kept => Some(Write(remove = outcomesOf(kept.job))))

  // Tries again after a conflict, until another call has removed the letter.
  @tailrec private def remove(letter: DeadLetter)(write: Letter => Option[Write]): Boolean = {
    val key    = keyOf(letter)
    val isDone = for {
      row    <- store.get(Set(key)).get(key)
      change <- write(Records.letter.decode(row.text))
    } yield (removal(key, row.version) ++ change).saveTo(store)
    isDone match {
      case Some(false) => remove(letter)(write)
      case result      => result.nonEmpty
    }
  }

  private def removal(key: Key, version: Long): Write = Write(expect = Map(key -> version), remove = Set(key))

  private def keyOf(letter: DeadLetter): Key = Key(Keys.letters(letter.policy), letter.id)
}
