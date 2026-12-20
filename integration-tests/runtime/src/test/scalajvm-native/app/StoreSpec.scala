package app

import scala.concurrent.duration.*

import crucible.runtime.Store
import crucible.runtime.Store.*

/**
  * What runtimes rely on in a store, beyond what the other suites show through a runtime.
  */
abstract class StoreSpec extends RuntimeSuite {
  // Texts with spaces and an escape, which a store that reads the JSON may spell in its own way or refuse.
  private def partition(name: String)                                                = Partition("test", s"""{ "name" : "\\u0000$name" }""")
  private def key(name: String): Key                                                 = Key(s"""[ "\\u0000$name" ]""")
  private val (one, two, many)                                                       = (key("one"), key("two"), key("many"))
  private def read(store: Store, partition: Partition, after: Long, limit: Int = 10) = store.read(partition, many, after, limit)
  private def take(store: Store, keys: Key*)(lease: FiniteDuration = 1.minute)       = store.take(keys.toSet, lease)
  private def wake(store: Store, partition: Partition, key: Key, wake: Wake): Unit   = assert(
    store.write(partition, Map(key -> Change(wake = Some(wake))))
  )

  // A store may take a key some time after its wake time, so a take that must find one is tried again for a while.
  private def takeSoon(take: => Option[Claim]): Claim =
    Iterator.fill(500)(take.orElse { Thread.sleep(10); None }).flatten.nextOption().getOrElse(fail("nothing was taken"))

  test("many nodes can connect to a new store at the same time") {
    val connect = open()
    val a       = partition("a")
    val writes  = runTogether(List.fill(20)(() => connect().write(a, Map(one -> Change(expect = Some(0L), put = Some("1"))))))
    assertEquals(writes.count(identity), 1)
  }

  test("writes to the same keys at the same time only conflict when they expect another version") {
    val connect = open()
    val a       = partition("a")
    val changes = Map(one -> Change(put = Some("1")), many -> Change(append = Vector("2")), two -> Change(wake = Some(Wake.Start)))
    assertEquals(runTogether(List.fill(20)(() => connect().write(a, changes))).distinct, List(true))
    assertEquals(connect().get(a, Set(one)), Map(one -> Value(20L, "1")))
    assertEquals(read(connect(), a, 0, limit = 30).map(_.position), (1L to 20L).toVector)
  }

  test("the changes of a write are made all or not at all") {
    val store   = open()()
    val a       = partition("a")
    val other   = key("other")
    def all     = (store.get(a, Set(one, other)), read(store, a, 0))
    val changes = Map(
      one   -> Change(expect = Some(0L), put = Some("1")),
      other -> Change(put = Some("2")),
      many  -> Change(expect = Some(0L), append = Vector("3", "4")),
      two   -> Change(wake = Some(Wake.Start))
    )
    // Another stream first, so that a store that numbers the entries of all streams together reads the wrong ones.
    assert(store.write(a, Map(key("before") -> Change(append = Vector("5")))))
    assert(!store.write(a, changes.updated(many, Change(expect = Some(1L), append = Vector("3", "4")))))
    assert(!store.write(a, changes.updated(one, Change(expect = Some(1L), put = Some("1")))))
    assertEquals((all, take(store, two)()), ((Map.empty, Vector.empty), None))
    // It has the version 0, as one that was never written.
    wake(store, a, one, Wake.Set(None))
    assert(store.write(a, changes))
    assert(!store.write(a, changes))
    assertEquals(all, (Map(one -> Value(1L, "1"), other -> Value(1L, "2")), Vector(Entry(1L, "3"), Entry(2L, "4"))))
    assertEquals(takeSoon(take(store, two)()), Claim(a, two, 1L, None))
    assert(!store.write(a, Map(one -> Change(expect = Some(1L)), many -> Change(expect = Some(1L), trim = Some(1L)))))
    assert(!store.write(a, Map(one -> Change(expect = Some(0L)), many -> Change(expect = Some(2L), trim = Some(1L)))))
    assert(!store.write(a, Map(one -> Change(put = Some("3")), many -> Change(expect = Some(1L), append = Vector("5"), trim = Some(1L)))))
    assertEquals(read(store, a, 0).size, 2)
    assertEquals(store.get(a, Set(one)), Map(one -> Value(1L, "1")))
    assert(store.write(a, Map(one -> Change(expect = Some(1L)), many -> Change(expect = Some(2L)))))
  }

  test("a stream is read a few entries at once, and trimming it changes neither its version nor the positions of the others") {
    val store = open()()
    val a     = partition("a")
    assert(store.write(a, Map(many -> Change(append = Vector("1", "2", "3", "4")))))
    assertEquals(read(store, a, 1, limit = 2), Vector(Entry(2L, "2"), Entry(3L, "3")))
    assert(store.write(a, Map(many -> Change(trim = Some(2L)))))
    assertEquals(read(store, a, 0), Vector(Entry(3L, "3"), Entry(4L, "4")))
    assert(store.write(a, Map(many -> Change(trim = Some(1L)))))
    assertEquals(read(store, a, 3), Vector(Entry(4L, "4")))
    assert(store.write(a, Map(many -> Change(expect = Some(4L), trim = Some(4L)))))
    assertEquals(read(store, a, 0), Vector.empty)
    assert(store.write(a, Map(many -> Change(expect = Some(4L), append = Vector("5")))))
    assertEquals(read(store, a, 0), Vector(Entry(5L, "5")))
    // Both at once, which replaces the entries.
    assert(store.write(a, Map(many -> Change(append = Vector("6", "7"), trim = Some(5L)))))
    assertEquals(read(store, a, 0), Vector(Entry(6L, "6"), Entry(7L, "7")))
    assert(store.write(a, Map(many -> Change(append = Vector("8", "9"), trim = Some(8L)))))
    assertEquals(read(store, a, 0), Vector(Entry(9L, "9")))
  }

  test("the same key in two partitions is separate") {
    val store                                      = open()()
    val (a, b)                                     = (partition("a"), partition("b"))
    // The same id, in a partition with another name.
    val other                                      = a.copy(name = "other")
    def write(partition: Partition, value: String) = store.write(
      partition,
      Map(
        one  -> Change(expect = Some(0L), put = Some(value), wake = Some(Wake.Start)),
        many -> Change(expect = Some(0L), append = Vector(value))
      )
    )
    assert(write(a, "1"))
    assert(write(b, "2"))
    assert(store.write(b, Map(one -> Change(put = Some("3")))))
    assert(store.write(other, Map(one -> Change(expect = Some(0L)), two -> Change(put = Some("2")))))
    assertEquals(List(a, b, other).map(store.get(_, Set(one)).get(one).map(_.version)), List(Some(1L), Some(2L), None))
    assertEquals(List(a, b, other).map(read(store, _, 0)), List(Vector(Entry(1L, "1")), Vector(Entry(1L, "2")), Vector.empty))
    val claims                                     = List.fill(2)(takeSoon(take(store, one)()))
    assertEquals(claims.toSet, Set(Claim(a, one, 2L, Some("1")), Claim(b, one, 3L, Some("3"))))
    assertEquals(take(store, one)(), None)
  }

  test("the ids and the keys can be long, even when they can't be compressed") {
    val store  = open()()
    val random = new scala.util.Random(1)
    def long() = random.alphanumeric.take(10000).mkString
    val a      = Partition("test", s"\"${long()}\"")
    val ids    = long()
    val (k, l) = (Key(s"\"${ids}1\""), Key(s"\"${ids}2\""))
    assert(store.write(a, Map(k -> Change(put = Some("1")), l -> Change(put = Some("2")), many -> Change(append = Vector("3")))))
    assertEquals(store.get(a, Set(k, l)), Map(k -> Value(1L, "1"), l -> Value(1L, "2")))
    assertEquals(read(store, a, 0), Vector(Entry(1L, "3")))
  }

  test("a key is taken once when many nodes look for it at the same time, and changing its wake time keeps its version") {
    val connect = open()
    val a       = partition("a")
    wake(connect(), a, one, Wake.Start)
    val claims  = runTogether(List.fill(20)(() => connect().take(Set(one), 1.minute))).flatten
    assert(claims.size <= 1)
    val claim   = claims.headOption.getOrElse(takeSoon(take(connect(), one)()))
    assertEquals(claim, Claim(a, one, 1L, None))
    val renewal = Map(one -> Change(expect = Some(1L), wake = Some(Wake.Set(Some(1.minute)))))
    assertEquals(List.fill(2)(connect().write(a, renewal)), List(true, true))
  }

  test("only the keys that are asked for are taken, by one node at a time, until the end of the lease") {
    val connect = open()
    val store   = connect()
    val node    = connect()
    val a       = partition("a")
    wake(store, a, one, Wake.Start)
    assertEquals(take(store, two)(), None)
    val first   = takeSoon(take(store, two, one)(500.millis))
    assertEquals((first.key, first.version), (one, 1L))
    assertEquals(take(node, one)(), None)
    // Another key of the same partition.
    wake(store, a, two, Wake.Start)
    assertEquals(takeSoon(take(node, one, two)()).key, two)
    Thread.sleep(550)
    // It can still write after its lease, until another node takes the key.
    assert(store.write(a, Map(one -> Change(expect = Some(1L)))))
    assertEquals(takeSoon(take(node, one)()).version, 2L)
    assert(!store.write(a, Map(one -> Change(expect = Some(1L), wake = Some(Wake.Set(None))))))
    assertEquals(take(store, one)(), None)
    assert(node.write(a, Map(one -> Change(expect = Some(2L), put = Some("1"), wake = Some(Wake.Set(Some(Duration.Zero)))))))
    assertEquals(takeSoon(take(store, one)()), Claim(a, one, 4L, Some("1")))
    assert(store.write(a, Map(one -> Change(wake = Some(Wake.Set(None))))))
    assertEquals(take(store, one)(1.milli), None)
  }

  test("a key is taken once its wake time has come, which starting it keeps and which can be made sooner, replaced or removed") {
    val store   = open()()
    val a       = partition("a")
    def takeOne = take(store, one)(1.milli)
    wake(store, a, one, Wake.Advance(1.second))
    wake(store, a, one, Wake.Start)
    wake(store, a, one, Wake.Advance(1.minute))
    assertEquals(takeOne, None)
    Thread.sleep(1050)
    assertEquals(takeSoon(takeOne).key, one)
    wake(store, a, one, Wake.Set(Some(1.minute)))
    Thread.sleep(20)
    assertEquals(takeOne, None)
    wake(store, a, one, Wake.Advance(Duration.Zero))
    assertEquals(takeSoon(takeOne).key, one)
    wake(store, a, one, Wake.Set(None))
    Thread.sleep(20)
    assertEquals(takeOne, None)
    // The key whose time came first isn't left behind.
    wake(store, a, one, Wake.Start)
    wake(store, a, two, Wake.Start)
    assertEquals(List.fill(2)(takeSoon(take(store, one, two)())).map(_.key).toSet, Set(one, two))
  }
}
