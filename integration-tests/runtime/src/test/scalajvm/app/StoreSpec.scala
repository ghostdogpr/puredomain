package app

import scala.concurrent.duration.*

import crucible.runtime.Store
import crucible.runtime.Store.*

/**
  * What runtimes rely on in a store, beyond what the other suites show through a runtime.
  */
abstract class StoreSpec extends munit.FunSuite with Stores {
  // An id with spaces, which a store that reads the JSON may spell in its own way.
  private def partition(name: String)                              = Partition("test", s"""{ "name" : "$name" }""")
  private def key(name: String): Key                               = Key(List("test", name))
  private def entries(values: String*)                             = Entries("queue", values.toVector)
  private def take(store: Store, lease: FiniteDuration = 1.minute) = store.take(List("queue"), lease, 10)

  private def finish(store: Store, claim: Claim, done: Int, expect: Map[Key, Long] = Map.empty): Boolean =
    store.write(claim.partition, Batch(expect = expect, finish = Some(Finish.Remove(claim, done))))

  // A store may take entries some time after they can be taken, so a take that must find some is tried again for a while.
  private def takeSoon(take: => Option[Claim]): Claim =
    Iterator.fill(500)(take.orElse { Thread.sleep(10); None }).flatten.nextOption().getOrElse(fail("nothing was taken"))

  private def add(store: Store, entry: String, after: FiniteDuration = Duration.Zero): Unit =
    assert(store.write(partition("a"), Batch(add = Vector(Entries("queue", Vector(entry), after)))))

  test("a batch is written whole or not at all") {
    val store            = open()()
    val a                = partition("a")
    // The names of one key start with those of the other.
    val (one, two, many) = (key("one"), Key(List("test", "one", "two")), key("many"))
    def all              = (store.get(a, Set(one, two)), store.read(a, many, 0))
    val batch            = Batch(
      expect = Map(one -> 0L, many -> 0L),
      put = Map(one -> "1", two -> "2"),
      append = Map(many -> Vector("3", "4")),
      add = Vector(entries("6"))
    )
    // Another stream first, so that a store that numbers the entries of all streams together reads the wrong ones.
    assert(store.write(a, Batch(append = Map(key("before") -> Vector("5")))))
    assert(!store.write(a, batch.copy(expect = Map(one -> 0L, many -> 1L))))
    assert(!store.write(a, batch.copy(expect = Map(one -> 1L, many -> 0L))))
    assertEquals((all, take(store).map(_.entries)), ((Map.empty, Vector.empty), None))
    assert(store.write(a, batch))
    assert(!store.write(a, batch))
    assertEquals(all, (Map(one -> Versioned(1L, "1"), two -> Versioned(1L, "2")), Vector("3", "4")))
    assertEquals(takeSoon(take(store)).entries, Vector("6"))
    assertEquals(store.read(a, many, 1), Vector("4"))
    assert(store.write(a, Batch(expect = Map(one -> 1L, many -> 2L))))
  }

  test("keys whose names differ are kept apart, whatever their names contain") {
    val store  = open()()
    val a      = partition("a")
    val values = List(List("a", "b"), List("a,b"), List("a\",\"b"), List("ab"), List("a\u0000b"), List("a\\", "b"), List("a", "b", ""))
      .map(Key(_))
      .zipWithIndex
      .map((key, n) => key -> n.toString)
      .toMap
    assert(store.write(a, Batch(expect = values.map((key, _) => key -> 0L), put = values)))
    assertEquals(store.get(a, values.keySet), values.map((key, value) => key -> Versioned(1L, value)))
  }

  test("the same key and the same queue in two partitions are separate, and a key is listed for each partition that has it") {
    val store                                      = open()()
    val (a, b)                                     = (partition("a"), partition("b"))
    // The same id, in a partition with another name.
    val other                                      = a.copy(name = "other")
    val (one, many)                                = (key("one"), key("many"))
    def write(partition: Partition, value: String) = store.write(
      partition,
      Batch(
        expect = Map(one -> 0L, many -> 0L),
        put = Map(one -> value),
        append = Map(many -> Vector(value)),
        add = Vector(entries(value))
      )
    )
    assertEquals(store.list(one), Map.empty)
    assert(write(a, "1"))
    assert(write(b, "2"))
    assert(store.write(b, Batch(put = Map(one -> "3"))))
    assert(store.write(other, Batch(expect = Map(one -> 0L), put = Map(key("two") -> "2"))))
    assertEquals(store.list(one), Map(a -> Versioned(1L, "1"), b -> Versioned(2L, "3")))
    assertEquals(List(a, b, other).map(store.get(_, Set(one)).get(one).map(_.version)), List(Some(1L), Some(2L), None))
    assertEquals(List(a, b, other).map(store.read(_, many, 0)), List(Vector("1"), Vector("2"), Vector.empty))
    val claims                                     = List.fill(2)(takeSoon(take(store)))
    assertEquals(claims.map(c => c.partition -> c.entries).toMap, Map(a -> Vector("1"), b -> Vector("2")))
    claims.foreach { claim =>
      assert(!store.write(other, Batch(finish = Some(Finish.Remove(claim, 1)))))
      assert(finish(store, claim, 1))
    }
  }

  test("entries are taken in order, a few at once, by one taker for each partition, and finishing some leaves the others") {
    val connect                                                     = open()
    val store                                                       = connect()
    val node                                                        = connect()
    val (a, b)                                                      = (partition("a"), partition("b"))
    def add(partition: Partition, values: String*)                  = assert(store.write(partition, Batch(add = Vector(entries(values*)))))
    def take(lease: FiniteDuration = 1.minute, from: Store = store) = from.take(List("other", "queue"), lease, limit = 2)
    add(a, "1", "2", "3")
    val first                                                       = takeSoon(take())
    assertEquals((first.partition, first.entries), (a, Vector("1", "2")))
    add(a, "4")
    assertEquals(take(), None)
    add(b, "5")
    val other                                                       = takeSoon(take())
    assertEquals((other.partition, other.entries), (b, Vector("5")))
    assert(finish(store, first, 1))
    assert(!finish(store, first, 1))
    val second                                                      = takeSoon(take(1.milli))
    assertEquals((second.partition, second.entries), (a, Vector("2", "3")))
    // Another node, whose tokens must differ from those of the first one too.
    val third                                                       = takeSoon(take(from = node))
    assertEquals((third.partition, third.entries), (second.partition, second.entries))
    assert(!finish(store, second, 2))
    assert(finish(store, third, 0))
    assert(finish(store, takeSoon(take()), 2))
    val last                                                        = takeSoon(take())
    assertEquals((last.partition, last.entries), (a, Vector("4")))
    assert(finish(store, last, 1))
    assert(finish(store, other, 1))
    // A queue that was emptied doesn't give its tokens again.
    add(b, "6")
    val again                                                       = takeSoon(take(1.milli))
    assert(!finish(store, other, 1))
    assertEquals((again.partition, again.entries), (b, Vector("6")))
    assertEquals(List(first, other, second, third, last, again).map(_.token).distinct.size, 6)
  }

  test("what was taken stays taken after a conflict, and can be finished after its lease until it is taken again") {
    val store  = open()()
    add(store, "1")
    add(store, "2")
    val first  = takeSoon(take(store))
    assert(!finish(store, first, 1, expect = Map(key("one") -> 1L)))
    assertEquals(take(store), None)
    assert(finish(store, first, 0))
    val second = takeSoon(take(store, 1.milli))
    assertEquals(second.entries, Vector("1", "2"))
    Thread.sleep(20)
    assert(finish(store, second, 1))
    assertEquals(takeSoon(take(store)).entries, Vector("2"))
  }

  test("an entry is taken once its delay is over, after those that are due before it, and one added while others are taken comes after them") {
    val store = open()()
    add(store, "3", 1.minute)
    add(store, "2", 1.second)
    add(store, "1")
    assertEquals(takeSoon(take(store, 1.milli)).entries, Vector("1"))
    Thread.sleep(1050)
    val held  = takeSoon(take(store))
    assertEquals(held.entries, Vector("1", "2"))
    add(store, "4")
    assert(finish(store, held, 2))
    assertEquals(takeSoon(take(store)).entries, Vector("4"))
  }

  test("replacing the first entry keeps its place before the others, and its line waits for the delay") {
    val store                 = open()()
    def replace(claim: Claim) = store.write(claim.partition, Batch(finish = Some(Finish.Replace(claim, "10", 1.second))))
    add(store, "1")
    add(store, "2")
    val first                 = takeSoon(take(store))
    assert(replace(first))
    assert(!replace(first))
    add(store, "3")
    assertEquals(take(store), None)
    Thread.sleep(1050)
    assertEquals(takeSoon(take(store)).entries, Vector("10", "2", "3"))
  }
}
