package puredomain.runtime.internal

import scala.annotation.tailrec

import puredomain.runtime.{DeadLetter, Store}
import puredomain.runtime.Store.Key
import puredomain.runtime.internal.Records.{Job, Letter}

final private[runtime] class DeadLetters(store: Store, policies: List[String], clock: () -> Long) {

  def all: List[DeadLetter] = policies.flatMap(letters).map(_.letter.deadLetter)

  def of(aggregate: String, id: String): List[(letter: Letter, removal: Write)] =
    policies.flatMap(letters).filter(entry => entry.letter.deadLetter.aggregate == aggregate && entry.letter.id == id)

  private def letters(policy: String): List[(letter: Letter, removal: Write)] =
    store.list(Keys.letters(policy), None, isReversed = false, Int.MaxValue).toList.map { (id, row) =>
      (Records.letter.decode(row.text), removal(Key(Keys.letters(policy), id), row.version))
    }

  // Commit both changes together so a crash cannot lose the failed event.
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
