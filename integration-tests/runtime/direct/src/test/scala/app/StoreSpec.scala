package app

import scala.concurrent.duration.*

import crucible.runtime.Store.*

/**
  * What runtimes rely on in a store, beyond what the other suites show through a runtime.
  */
abstract class StoreSpec extends RuntimeSuite {
  private def kept(text: String): Kept                     = this.text.encode(text)
  // An id with a structure, such as a JSON object, which a store may spell in its own way.
  private def id(store: WatchedStore[Kept], name: String)  = store.records.encode(Record(List("id"), List(kept(name))))
  private def key(store: WatchedStore[Kept], name: String) = Key(List("test", name), id(store, "a"))

  private def add(store: WatchedStore[Kept], entry: String, after: FiniteDuration = Duration.Zero): Unit =
    assertEquals(store.write(Batch(queues = Queues(add = Vector(Entries("queue", kept("a"), Vector(kept(entry)), after))))).lower, Result.Done)

  test("a batch is written whole or not at all, and an existing value comes before a conflict") {
    val store            = newStore()
    val (one, two, many) = (key(store, "one"), key(store, "two"), key(store, "many"))
    def all              =
      (store.get(Set(one, two)).lower, store.read(many, 0).lower, store.take(List("queue"), 1.minute, 10).lower.map(_.entries))
    val batch            = Batch(
      Values(insert = Some((one, kept("first"))), expect = Map(two -> 0L), put = Map(two -> kept("2"))),
      Streams(expect = Map(many -> 0L), append = Map(many -> Vector(kept("x"), kept("y")))),
      Queues(add = Vector(Entries("queue", kept("a"), Vector(kept("job")))))
    )
    // Another stream first, so that a store that numbers the entries of all streams together reads the wrong ones.
    assertEquals(store.write(Batch(streams = Streams(append = Map(key(store, "before") -> Vector(kept("z")))))).lower, Result.Done)
    assertEquals(store.write(batch.copy(streams = batch.streams.copy(expect = Map(many -> 1L)))).lower, Result.Conflict)
    assertEquals(store.write(Batch(Values(insert = batch.values.insert, expect = Map(key(store, "other") -> 1L)))).lower, Result.Conflict)
    assertEquals(all, (Map.empty, Vector.empty, None))
    assertEquals(store.write(batch).lower, Result.Done)
    assertEquals(store.write(batch.copy(values = batch.values.copy(insert = Some((one, kept("second")))))).lower, Result.Exists(kept("first")))
    assertEquals(
      all,
      (
        Map(one -> Versioned(1L, kept("first")), two -> Versioned(1L, kept("2"))),
        Vector(kept("x"), kept("y")),
        Some(Vector(kept("job")))
      )
    )
    assertEquals(store.read(many, 1).lower, Vector(kept("y")))
  }

  test("entries are taken in order, a few at once, by one taker for each id, and finishing some leaves the others") {
    val store                                                                    = newStore()
    val node                                                                     = store.node()
    def add(name: String, entries: String*)                                      =
      store.write(Batch(queues = Queues(add = Vector(Entries("queue", id(store, name), entries.map(kept).toVector))))).lower
    def take(lease: FiniteDuration = 1.minute, from: WatchedStore[Kept] = store) = from.take(List("other", "queue"), lease, limit = 2).lower
    def finish(claim: Option[Claim[Kept]], done: Int)                            = store.write(Batch(queues = Queues(finish = claim.map((_, done))))).lower
    def entries(claim: Option[Claim[Kept]])                                      = claim.map(c => (c.id, c.entries))
    add("a", "1", "2", "3"): Unit
    val first                                                                    = take()
    assertEquals(entries(first), Some((id(store, "a"), Vector(kept("1"), kept("2")))))
    add("a", "4"): Unit
    assertEquals(take(), None)
    add("b", "5"): Unit
    val other                                                                    = take()
    assertEquals(entries(other), Some((id(store, "b"), Vector(kept("5")))))
    assertEquals(finish(first, 1), Result.Done)
    assertEquals(finish(first, 1), Result.Conflict)
    val second                                                                   = take(1.milli)
    assertEquals(entries(second), Some((id(store, "a"), Vector(kept("2"), kept("3")))))
    Thread.sleep(20)
    // Another node, whose tokens must differ from those of the first one too.
    val third                                                                    = take(from = node)
    assertEquals(entries(third), entries(second))
    assertEquals(finish(second, 2), Result.Conflict)
    assertEquals(finish(third, 0), Result.Done)
    assertEquals(finish(take(), 2), Result.Done)
    val last                                                                     = take()
    assertEquals(entries(last), Some((id(store, "a"), Vector(kept("4")))))
    assertEquals(finish(last, 1), Result.Done)
    assertEquals(finish(other, 1), Result.Done)
    // A queue that was emptied doesn't give its tokens again.
    add("b", "6"): Unit
    val again                                                                    = take(1.milli)
    assertEquals(finish(other, 1), Result.Conflict)
    assertEquals(entries(again), Some((id(store, "b"), Vector(kept("6")))))
    assertEquals(List(first, other, second, third, last, again).flatten.map(_.token).distinct.size, 6)
  }

  test("what was taken stays taken after a conflict, and can be finished after its lease until it is taken again") {
    val store                                                                                   = newStore()
    def take(lease: FiniteDuration)                                                             = store.take(List("queue"), lease, 10).lower
    def finish(claim: Option[Claim[Kept]], done: Int, expect: Map[Key[Kept], Long] = Map.empty) =
      store.write(Batch(Values(expect = expect), queues = Queues(finish = claim.map((_, done))))).lower
    add(store, "1")
    add(store, "2")
    val first                                                                                   = take(1.minute)
    assertEquals(finish(first, 1, expect = Map(key(store, "one") -> 1L)), Result.Conflict)
    assertEquals(take(1.minute), None)
    assertEquals(finish(first, 0), Result.Done)
    val second                                                                                  = take(1.milli)
    assertEquals(second.map(_.entries), Some(Vector(kept("1"), kept("2"))))
    Thread.sleep(20)
    assertEquals(finish(second, 1), Result.Done)
    assertEquals(take(1.minute).map(_.entries), Some(Vector(kept("2"))))
  }

  test("an entry is taken once its delay is over, after those that are due before it, and one added while others are taken comes after them") {
    val store                       = newStore()
    def take(lease: FiniteDuration) = store.take(List("queue"), lease, 10).lower
    add(store, "last", 1.minute)
    add(store, "second", 200.millis)
    add(store, "first")
    assertEquals(take(1.milli).map(_.entries), Some(Vector(kept("first"))))
    Thread.sleep(250)
    val held                        = take(1.minute)
    assertEquals(held.map(_.entries), Some(Vector(kept("first"), kept("second"))))
    // Even with a negative delay.
    add(store, "late", (-1).minute)
    assertEquals(store.write(Batch(queues = Queues(finish = held.map((_, 2))))).lower, Result.Done)
    assertEquals(take(1.minute).map(_.entries), Some(Vector(kept("late"))))
  }
}
