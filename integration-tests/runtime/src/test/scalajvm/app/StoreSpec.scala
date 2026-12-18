package app

import scala.concurrent.duration.*

import crucible.runtime.Store.*

/**
  * What runtimes rely on in a store, beyond what the other suites show through a runtime.
  */
abstract class StoreSpec extends RuntimeSuite {
  private def encode(text: String): Kept                                        = this.text.encode(text)
  // An id with a structure, such as a JSON object, which a store may spell in its own way.
  private def id(store: WatchedStore[Kept], name: String)                       = store.records.encode(Record(List("id"), List(encode(name))))
  private def partition(store: WatchedStore[Kept], name: String)                = Partition("test", id(store, name))
  private def key(name: String): Key[Kept]                                      = Key(List("test", name))
  private def entries(queue: String, values: String*)                           = Entries(queue, values.map(encode).toVector)
  private def take(store: WatchedStore[Kept], lease: FiniteDuration = 1.minute) = store.take(List("queue"), lease, 10)

  private def finish(store: WatchedStore[Kept], claim: Claim[Kept], done: Int, expect: Map[Key[Kept], Long] = Map.empty): Boolean =
    store.write(claim.partition, Batch(expect = expect, finish = Some(Finish.Remove(claim, done))))

  // A store may take entries some time after they can be taken, so a take that must find some is tried again for a while.
  private def takeSoon(take: => Option[Claim[Kept]]): Claim[Kept] =
    Iterator.fill(500)(take.orElse { Thread.sleep(10); None }).flatten.nextOption().getOrElse(fail("nothing was taken"))

  private def add(store: WatchedStore[Kept], entry: String, after: FiniteDuration = Duration.Zero): Unit =
    assert(store.write(partition(store, "a"), Batch(add = Vector(entries("queue", entry).copy(after = after)))))

  test("a batch is written whole or not at all") {
    val store            = newStore()
    val a                = partition(store, "a")
    // The same names with and without an id are two keys.
    val (one, two, many) = (key("one"), key("one").copy(id = Some(id(store, "one"))), key("many"))
    def all              = (store.get(a, Set(one, two)), store.read(a, many, 0))
    val batch            = Batch(
      expect = Map(one -> 0L, many -> 0L),
      put = Map(one -> encode("1"), two -> encode("2")),
      append = Map(many -> Vector(encode("x"), encode("y"))),
      add = Vector(entries("queue", "job"))
    )
    // Another stream first, so that a store that numbers the entries of all streams together reads the wrong ones.
    assert(store.write(a, Batch(append = Map(key("before") -> Vector(encode("z"))))))
    assert(!store.write(a, batch.copy(expect = Map(one -> 0L, many -> 1L))))
    assert(!store.write(a, batch.copy(expect = Map(one -> 1L, many -> 0L))))
    assertEquals((all, take(store).map(_.entries)), ((Map.empty, Vector.empty), None))
    assert(store.write(a, batch))
    assert(!store.write(a, batch))
    assertEquals(all, (Map(one -> Versioned(1L, encode("1")), two -> Versioned(1L, encode("2"))), Vector(encode("x"), encode("y"))))
    assertEquals(takeSoon(take(store)).entries, Vector(encode("job")))
    assertEquals(store.read(a, many, 1), Vector(encode("y")))
    assert(store.write(a, Batch(expect = Map(one -> 1L, many -> 2L))))
  }

  test("the same key and the same queue in two partitions are separate, and a key is listed for each partition that has it") {
    val store                                           = newStore()
    val (a, b)                                          = (partition(store, "a"), partition(store, "b"))
    // The same id, in a partition with another name.
    val other                                           = a.copy(name = "other")
    val (one, many)                                     = (key("one"), key("many"))
    def write(partition: Partition[Kept], text: String) = store.write(
      partition,
      Batch(
        expect = Map(one -> 0L, many -> 0L),
        put = Map(one -> encode(text)),
        append = Map(many -> Vector(encode(text))),
        add = Vector(entries("queue", text))
      )
    )
    assertEquals(store.list(one), Map.empty)
    assert(write(a, "in a"))
    assert(write(b, "in b"))
    assert(store.write(b, Batch(put = Map(one -> encode("in b again")))))
    assert(store.write(other, Batch(expect = Map(one -> 0L), put = Map(key("two") -> encode("2")))))
    assertEquals(store.list(one), Map(a -> Versioned(1L, encode("in a")), b -> Versioned(2L, encode("in b again"))))
    assertEquals(List(a, b, other).map(store.get(_, Set(one)).get(one).map(_.version)), List(Some(1L), Some(2L), None))
    assertEquals(List(a, b, other).map(store.read(_, many, 0)), List(Vector(encode("in a")), Vector(encode("in b")), Vector.empty))
    val claims                                          = List.fill(2)(takeSoon(take(store)))
    assertEquals(claims.map(c => c.partition -> c.entries).toMap, Map(a -> Vector(encode("in a")), b -> Vector(encode("in b"))))
    claims.foreach { claim =>
      assert(!store.write(other, Batch(finish = Some(Finish.Remove(claim, 1)))))
      assert(finish(store, claim, 1))
    }
  }

  test("entries are taken in order, a few at once, by one taker for each partition, and finishing some leaves the others") {
    val store                                                                    = newStore()
    val node                                                                     = store.node()
    val (a, b)                                                                   = (partition(store, "a"), partition(store, "b"))
    def add(partition: Partition[Kept], values: String*)                         = assert(store.write(partition, Batch(add = Vector(entries("queue", values*)))))
    def take(lease: FiniteDuration = 1.minute, from: WatchedStore[Kept] = store) = from.take(List("other", "queue"), lease, limit = 2)
    add(a, "1", "2", "3")
    val first                                                                    = takeSoon(take())
    assertEquals((first.partition, first.entries), (a, Vector(encode("1"), encode("2"))))
    add(a, "4")
    assertEquals(take(), None)
    add(b, "5")
    val other                                                                    = takeSoon(take())
    assertEquals((other.partition, other.entries), (b, Vector(encode("5"))))
    assert(finish(store, first, 1))
    assert(!finish(store, first, 1))
    val second                                                                   = takeSoon(take(1.milli))
    assertEquals((second.partition, second.entries), (a, Vector(encode("2"), encode("3"))))
    // Another node, whose tokens must differ from those of the first one too.
    val third                                                                    = takeSoon(take(from = node))
    assertEquals((third.partition, third.entries), (second.partition, second.entries))
    assert(!finish(store, second, 2))
    assert(finish(store, third, 0))
    assert(finish(store, takeSoon(take()), 2))
    val last                                                                     = takeSoon(take())
    assertEquals((last.partition, last.entries), (a, Vector(encode("4"))))
    assert(finish(store, last, 1))
    assert(finish(store, other, 1))
    // A queue that was emptied doesn't give its tokens again.
    add(b, "6")
    val again                                                                    = takeSoon(take(1.milli))
    assert(!finish(store, other, 1))
    assertEquals((again.partition, again.entries), (b, Vector(encode("6"))))
    assertEquals(List(first, other, second, third, last, again).map(_.token).distinct.size, 6)
  }

  test("what was taken stays taken after a conflict, and can be finished after its lease until it is taken again") {
    val store  = newStore()
    add(store, "1")
    add(store, "2")
    val first  = takeSoon(take(store))
    assert(!finish(store, first, 1, expect = Map(key("one") -> 1L)))
    assertEquals(take(store), None)
    assert(finish(store, first, 0))
    val second = takeSoon(take(store, 1.milli))
    assertEquals(second.entries, Vector(encode("1"), encode("2")))
    Thread.sleep(20)
    assert(finish(store, second, 1))
    assertEquals(takeSoon(take(store)).entries, Vector(encode("2")))
  }

  test("an entry is taken once its delay is over, after those that are due before it, and one added while others are taken comes after them") {
    val store = newStore()
    add(store, "last", 1.minute)
    add(store, "second", 1.second)
    add(store, "first")
    assertEquals(takeSoon(take(store, 1.milli)).entries, Vector(encode("first")))
    Thread.sleep(1050)
    val held  = takeSoon(take(store))
    assertEquals(held.entries, Vector(encode("first"), encode("second")))
    // Even with a negative delay.
    add(store, "late", (-1).minute)
    assert(finish(store, held, 2))
    assertEquals(takeSoon(take(store)).entries, Vector(encode("late")))
  }

  test("replacing the first entry keeps its place before the others, and its line waits for the delay") {
    val store                       = newStore()
    def replace(claim: Claim[Kept]) = store.write(claim.partition, Batch(finish = Some(Finish.Replace(claim, encode("1 again"), 1.second))))
    add(store, "1")
    add(store, "2")
    val first                       = takeSoon(take(store))
    assert(replace(first))
    assert(!replace(first))
    add(store, "3")
    assertEquals(take(store), None)
    Thread.sleep(1050)
    assertEquals(takeSoon(take(store)).entries, Vector(encode("1 again"), encode("2"), encode("3")))
  }
}
