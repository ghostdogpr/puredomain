package app

import scala.annotation.tailrec
import scala.concurrent.duration.*

import crucible.runtime.Store.*

/**
  * What runtimes rely on in a store, beyond what the other suites show through a runtime.
  */
abstract class StoreSpec extends RuntimeSuite {
  private def encode(text: String): Kept                   = this.text.encode(text)
  // An id with a structure, such as a JSON object, which a store may spell in its own way.
  private def id(store: WatchedStore[Kept], name: String)  = store.records.encode(Record(List("id"), List(encode(name))))
  private def key(store: WatchedStore[Kept], name: String) = Key(List("test", name), id(store, "a"))

  // A store may take entries some time after they can be taken, so a take that must find some is tried again for a while.
  @tailrec private def takeSoon(take: => Option[Claim[Kept]], attempts: Int = 500): Claim[Kept] = take match {
    case Some(claim)          => claim
    case None if attempts > 1 =>
      Thread.sleep(10)
      takeSoon(take, attempts - 1)
    case None                 => fail("nothing was taken")
  }

  private def add(store: WatchedStore[Kept], entry: String, after: FiniteDuration = Duration.Zero): Unit =
    assertEquals(store.write(Batch(queues = Queues(add = Vector(Entries("queue", encode("a"), Vector(encode(entry)), after))))).lower, Result.Done)

  test("a batch is written whole or not at all, and an existing value comes before a conflict") {
    val store            = newStore()
    val (one, two, many) = (key(store, "one"), key(store, "two"), key(store, "many"))
    def all              = (store.get(Set(one, two)).lower, store.read(many, 0).lower)
    def take             = store.take(List("queue"), 1.minute, 10).lower
    val batch            = Batch(
      Values(insert = Some((one, encode("first"))), expect = Map(two -> 0L), put = Map(two -> encode("2"))),
      Streams(expect = Map(many -> 0L), append = Map(many -> Vector(encode("x"), encode("y")))),
      Queues(add = Vector(Entries("queue", encode("a"), Vector(encode("job")))))
    )
    // Another stream first, so that a store that numbers the entries of all streams together reads the wrong ones.
    assertEquals(store.write(Batch(streams = Streams(append = Map(key(store, "before") -> Vector(encode("z")))))).lower, Result.Done)
    assertEquals(store.write(batch.copy(streams = batch.streams.copy(expect = Map(many -> 1L)))).lower, Result.Conflict)
    assertEquals(store.write(Batch(Values(insert = batch.values.insert, expect = Map(key(store, "other") -> 1L)))).lower, Result.Conflict)
    assertEquals((all, take.map(_.entries)), ((Map.empty, Vector.empty), None))
    assertEquals(store.write(batch).lower, Result.Done)
    assertEquals(store.write(batch.copy(values = batch.values.copy(insert = Some((one, encode("second")))))).lower, Result.Exists(encode("first")))
    assertEquals(all, (Map(one -> Versioned(1L, encode("first")), two -> Versioned(1L, encode("2"))), Vector(encode("x"), encode("y"))))
    assertEquals(takeSoon(take).entries, Vector(encode("job")))
    assertEquals(store.read(many, 1).lower, Vector(encode("y")))
  }

  test("entries are taken in order, a few at once, by one taker for each id, and finishing some leaves the others") {
    val store                                                                    = newStore()
    val node                                                                     = store.node()
    def add(name: String, entries: String*)                                      =
      store.write(Batch(queues = Queues(add = Vector(Entries("queue", id(store, name), entries.map(encode).toVector))))).lower
    def take(lease: FiniteDuration = 1.minute, from: WatchedStore[Kept] = store) = from.take(List("other", "queue"), lease, limit = 2).lower
    def finish(claim: Claim[Kept], done: Int)                                    = store.write(Batch(queues = Queues(finish = Some(Finish.Remove(claim, done))))).lower
    add("a", "1", "2", "3"): Unit
    val first                                                                    = takeSoon(take())
    assertEquals((first.id, first.entries), (id(store, "a"), Vector(encode("1"), encode("2"))))
    add("a", "4"): Unit
    assertEquals(take(), None)
    add("b", "5"): Unit
    val other                                                                    = takeSoon(take())
    assertEquals((other.id, other.entries), (id(store, "b"), Vector(encode("5"))))
    assertEquals(finish(first, 1), Result.Done)
    assertEquals(finish(first, 1), Result.Conflict)
    val second                                                                   = takeSoon(take(1.milli))
    assertEquals((second.id, second.entries), (id(store, "a"), Vector(encode("2"), encode("3"))))
    // Another node, whose tokens must differ from those of the first one too.
    val third                                                                    = takeSoon(take(from = node))
    assertEquals((third.id, third.entries), (second.id, second.entries))
    assertEquals(finish(second, 2), Result.Conflict)
    assertEquals(finish(third, 0), Result.Done)
    assertEquals(finish(takeSoon(take()), 2), Result.Done)
    val last                                                                     = takeSoon(take())
    assertEquals((last.id, last.entries), (id(store, "a"), Vector(encode("4"))))
    assertEquals(finish(last, 1), Result.Done)
    assertEquals(finish(other, 1), Result.Done)
    // A queue that was emptied doesn't give its tokens again.
    add("b", "6"): Unit
    val again                                                                    = takeSoon(take(1.milli))
    assertEquals(finish(other, 1), Result.Conflict)
    assertEquals((again.id, again.entries), (id(store, "b"), Vector(encode("6"))))
    assertEquals(List(first, other, second, third, last, again).map(_.token).distinct.size, 6)
  }

  test("what was taken stays taken after a conflict, and can be finished after its lease until it is taken again") {
    val store                                                                           = newStore()
    def take(lease: FiniteDuration)                                                     = store.take(List("queue"), lease, 10).lower
    def finish(claim: Claim[Kept], done: Int, expect: Map[Key[Kept], Long] = Map.empty) =
      store.write(Batch(Values(expect = expect), queues = Queues(finish = Some(Finish.Remove(claim, done))))).lower
    add(store, "1")
    add(store, "2")
    val first                                                                           = takeSoon(take(1.minute))
    assertEquals(finish(first, 1, expect = Map(key(store, "one") -> 1L)), Result.Conflict)
    assertEquals(take(1.minute), None)
    assertEquals(finish(first, 0), Result.Done)
    val second                                                                          = takeSoon(take(1.milli))
    assertEquals(second.entries, Vector(encode("1"), encode("2")))
    Thread.sleep(20)
    assertEquals(finish(second, 1), Result.Done)
    assertEquals(takeSoon(take(1.minute)).entries, Vector(encode("2")))
  }

  test("an entry is taken once its delay is over, after those that are due before it, and one added while others are taken comes after them") {
    val store                       = newStore()
    def take(lease: FiniteDuration) = store.take(List("queue"), lease, 10).lower
    add(store, "last", 1.minute)
    add(store, "second", 1.second)
    add(store, "first")
    assertEquals(takeSoon(take(1.milli)).entries, Vector(encode("first")))
    Thread.sleep(1050)
    val held                        = takeSoon(take(1.minute))
    assertEquals(held.entries, Vector(encode("first"), encode("second")))
    // Even with a negative delay.
    add(store, "late", (-1).minute)
    assertEquals(store.write(Batch(queues = Queues(finish = Some(Finish.Remove(held, 2))))).lower, Result.Done)
    assertEquals(takeSoon(take(1.minute)).entries, Vector(encode("late")))
  }

  test("replacing the first entry keeps its place before the others, and its line waits for the delay") {
    val store                       = newStore()
    def take(lease: FiniteDuration) = store.take(List("queue"), lease, 10).lower
    def replace(claim: Claim[Kept]) = store.write(Batch(queues = Queues(finish = Some(Finish.Replace(claim, encode("1 again"), 1.second))))).lower
    add(store, "1")
    add(store, "2")
    val first                       = takeSoon(take(1.minute))
    assertEquals(replace(first), Result.Done)
    assertEquals(replace(first), Result.Conflict)
    add(store, "3")
    assertEquals(take(1.minute), None)
    Thread.sleep(1050)
    assertEquals(takeSoon(take(1.minute)).entries, Vector(encode("1 again"), encode("2"), encode("3")))
  }
}
