package puredomain.runtime.internal

import scala.collection.immutable.SeqMap

import puredomain.runtime.Store
import puredomain.runtime.Store.{Key, Schedule}

// The changes that are saved together. A test runs the tasks in the order of `schedule`.
final private[runtime] case class Write(
  expect: Map[Key, Long] = Map.empty,
  put: Map[Key, String] = Map.empty,
  remove: Set[Key] = Set.empty,
  schedule: SeqMap[Key, Schedule] = SeqMap.empty
) {
  def ++(that: Write): Write = Write(expect ++ that.expect, put ++ that.put, remove ++ that.remove, schedule ++ that.schedule)

  def isEmpty: Boolean = this == Write.Nothing

  def saveTo(store: Store): Boolean = store.write(expect, put, remove, schedule)
}

private[runtime] object Write {
  val Nothing: Write = Write()

  def all(writes: Iterable[Write]): Write = writes.foldLeft(Nothing)(_ ++ _)

  // Puts `text` if the row still has `version`.
  def change(key: Key, version: Long, text: String): Write = Write(expect = Map(key -> version), put = Map(key -> text))
}
