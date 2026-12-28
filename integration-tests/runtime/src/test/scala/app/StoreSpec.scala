package app

import scala.concurrent.duration.*

import puredomain.runtime.Store
import puredomain.runtime.Store.*

// Covers what runtimes rely on in a store and the other suites don't show.
abstract class StoreSpec extends RuntimeSuite {
  // The spaces and the escapes must be kept as they are. A store that parses the JSON may change them or refuse them.
  private def key(name: String, id: String = "a"): Key                         = Key(s"""[ "\\u0000$name" ]""", s"""{ "id" : "\\u0000$id" }""")
  private val (one, two, many)                                                 = (key("one"), key("two"), key("many"))
  private def read(store: Store, after: Long, limit: Int = 10)                 = store.read(many, after, limit)
  private def take(store: Store, keys: Key*)(lease: FiniteDuration = 1.minute) = store.take(keys.map(_.name).toSet, lease, limit = 1).headOption
  private def wake(store: Store, key: Key, wake: Wake): Unit                   = assert(store.write(Map(key -> Change(wake = Some(wake)))))

  // A store may find a key some time after its wake time, and nothing tells when, so this tries again for a while.
  private def takeSoon(take: => Option[Claim]): Claim =
    Iterator.fill(500)(take.orElse { Thread.sleep(10); None }).flatten.nextOption().getOrElse(fail("nothing was taken"))

  test("many nodes can connect to a new store at the same time") {
    val connect = open()
    val writes  = runTogether(List.fill(20)(() => connect().write(Map(one -> Change(expect = Some(0L), put = Some("1"))))))
    assertEquals(writes.count(identity), 1)
  }

  test("writes to the same keys at the same time only conflict when they expect another version") {
    val connect = open()
    val nodes   = List.fill(8)(connect())
    val changes = Map(one -> Change(put = Some("1")), many -> Change(append = Vector("2")), two -> Change(wake = Some(Wake.Start)))
    assertEquals(runTogether(nodes.map(node => () => node.write(changes))).distinct, List(true))
    nodes.foreach { node =>
      assertEquals(node.get(Set(one)), Map(one -> Value(8L, Some("1"))))
      assertEquals(read(node, 0).map(_.position), (1L to 8L).toVector)
    }
  }

  test("the changes of a write are made all or not at all") {
    val store   = open()()
    val other   = key("other")
    def all     = (store.get(Set(one, other)), read(store, 0))
    val changes = Map(
      one   -> Change(expect = Some(0L), put = Some("1")),
      other -> Change(put = Some("2")),
      many  -> Change(expect = Some(0L), append = Vector("3", "4")),
      two   -> Change(wake = Some(Wake.Start))
    )
    // Another stream comes first, to find a store that numbers the entries of all the streams together.
    assert(store.write(Map(key("before") -> Change(append = Vector("5")))))
    assert(!store.write(changes.updated(many, Change(expect = Some(1L), append = Vector("3", "4")))))
    assert(!store.write(changes.updated(one, Change(expect = Some(1L), put = Some("1")))))
    assertEquals((all, take(store, two)()), ((Map.empty, Vector.empty), None))
    // A wake time doesn't change the version, which is still 0.
    wake(store, one, Wake.Set(None))
    assert(store.write(changes))
    assert(!store.write(changes))
    assertEquals(all, (Map(one -> Value(1L, Some("1")), other -> Value(1L, Some("2"))), Vector(Entry(1L, "3"), Entry(2L, "4"))))
    assertEquals(takeSoon(take(store, two)()), Claim(two, Value(1L, None)))
    assert(!store.write(Map(one -> Change(expect = Some(1L)), many -> Change(expect = Some(1L), trim = Some(1L)))))
    assert(!store.write(Map(one -> Change(expect = Some(0L)), many -> Change(expect = Some(2L), trim = Some(1L)))))
    assert(!store.write(Map(one -> Change(put = Some("3")), many -> Change(expect = Some(1L), append = Vector("5"), trim = Some(1L)))))
    assertEquals(read(store, 0).size, 2)
    assertEquals(store.get(Set(one)), Map(one -> Value(1L, Some("1"))))
    assert(store.write(Map(one -> Change(expect = Some(1L)), many -> Change(expect = Some(2L)))))
  }

  test("a stream is read a few entries at once, and trimming it changes neither its version nor the positions of the others") {
    val store = open()()
    assert(store.write(Map(many -> Change(append = Vector("1", "2", "3", "4")))))
    assertEquals(store.get(Set(many)), Map(many -> Value(4L, None)))
    assertEquals(read(store, 1, limit = 2), Vector(Entry(2L, "2"), Entry(3L, "3")))
    assert(store.write(Map(many -> Change(trim = Some(2L)))))
    assertEquals(read(store, 0), Vector(Entry(3L, "3"), Entry(4L, "4")))
    assert(store.write(Map(many -> Change(trim = Some(1L)))))
    assertEquals(read(store, 3), Vector(Entry(4L, "4")))
    assert(store.write(Map(many -> Change(expect = Some(4L), trim = Some(4L)))))
    assertEquals(read(store, 0), Vector.empty)
    assert(store.write(Map(many -> Change(expect = Some(4L), append = Vector("5")))))
    assertEquals(read(store, 0), Vector(Entry(5L, "5")))
    // This replaces the entries.
    assert(store.write(Map(many -> Change(append = Vector("6", "7"), trim = Some(5L)))))
    assertEquals(read(store, 0), Vector(Entry(6L, "6"), Entry(7L, "7")))
    assert(store.write(Map(many -> Change(append = Vector("8", "9"), trim = Some(8L)))))
    assertEquals(read(store, 0), Vector(Entry(9L, "9")))
  }

  test("clearing a key removes its value, even if there is none, and gives it another version") {
    val store          = open()()
    def clear(v: Long) = store.write(Map(one -> Change(expect = Some(v), clear = true), two -> Change(put = Some("2"))))
    assert(clear(0))
    assertEquals(store.get(Set(one, two)), Map(one -> Value(1L, None), two -> Value(1L, Some("2"))))
    val put            = Change(expect = Some(1L), put = Some("1"), wake = Some(Wake.Set(Some(1.hour))), rank = Some(Rank("1", None)))
    assert(store.write(Map(one -> put)))
    assert(!clear(1))
    assertEquals(store.get(Set(one, two)), Map(one -> Value(2L, Some("1"), Some("1")), two -> Value(1L, Some("2"))))
    assert(clear(2))
    assertEquals(store.get(Set(one, two)), Map(one -> Value(3L, None, Some("1")), two -> Value(2L, Some("2"))))
    assertEquals(store.list(one.name, None, isReversed = false, None, 10), Vector(Line(one.id, "1", None)))
    assert(store.write(Map(one -> Change(expect = Some(3L), put = Some("1")))))
    assertEquals(store.get(Set(one)), Map(one -> Value(4L, Some("1"), Some("1"))))
  }

  test("keys with the same name or the same id are separate") {
    val store                            = open()()
    val (other, renamed)                 = (key("one", "b"), key("renamed"))
    def write(id: String, value: String) = store.write(
      Map(
        key("one", id)  -> Change(expect = Some(0L), put = Some(value), wake = Some(Wake.Start)),
        key("many", id) -> Change(expect = Some(0L), append = Vector(value))
      )
    )
    assert(write("a", "1"))
    assert(write("b", "2"))
    assert(store.write(Map(other -> Change(put = Some("3")), renamed -> Change(expect = Some(0L)))))
    assertEquals(store.get(Set(one, other, renamed)), Map(one -> Value(1L, Some("1")), other -> Value(2L, Some("3"))))
    val streams                          = List(many, key("many", "b"), key("several")).map(store.read(_, 0, 10))
    assertEquals(streams, List(Vector(Entry(1L, "1")), Vector(Entry(1L, "2")), Vector.empty))
    val claims                           = List.fill(2)(takeSoon(take(store, one)()))
    assertEquals(claims.toSet, Set(Claim(one, Value(2L, Some("1"))), Claim(other, Value(3L, Some("3")))))
    assertEquals(take(store, one)(), None)
  }

  test("the keys with a rank are listed a page at a time in both orders, all of them or those of a group, and keep their least rank") {
    val store                                                              = open()()
    val group                                                              = Some("[ \"\\u0000b\" ]")
    // Too long for an index.
    val long                                                               = Some(new scala.util.Random(1).alphanumeric.take(10000).mkString("\"", "", "\""))
    def put(name: String, id: String, rank: String, group: Option[String]) =
      key(name, id) -> Change(put = Some(s"$id "), rank = Some(Rank(rank, group)))
    def page(group: Option[String], isReversed: Boolean, after: Option[String] = None, limit: Int = 10) =
      store.list(one.name, group, isReversed, after, limit).map(line => (line.rank, line.value.getOrElse("")))
    assert(store.write(Map(put("one", "a", "3", group), put("one", "b", "1", None), put("one", "c", "2a", group), put("one", "d", "4", long))))
    assert(store.write(Map(put("two", "e", "1", group), put("many", "f", "2", None), key("one", "g") -> Change(put = Some("g ")))))
    assertEquals(store.list(one.name, group, isReversed = false, None, 1), Vector(Line(key("one", "c").id, "2a", Some("c "))))
    assertEquals(page(None, isReversed = false), Vector("1" -> "b ", "2a" -> "c ", "3" -> "a ", "4" -> "d "))
    assertEquals(page(None, isReversed = false, after = Some("2"), limit = 2), Vector("2a" -> "c ", "3" -> "a "))
    assertEquals(page(None, isReversed = true, after = Some("4"), limit = 2), Vector("3" -> "a ", "2a" -> "c "))
    assertEquals(page(group, isReversed = true), Vector("3" -> "a ", "2a" -> "c "))
    assertEquals(page(group, isReversed = true, after = Some("3")), Vector("2a" -> "c "))
    assertEquals(page(long, isReversed = false), Vector("4" -> "d "))
    // A later rank doesn't move a key, an earlier one does, and a write that conflicts doesn't.
    assert(store.write(Map(put("one", "b", "5", None), put("one", "a", "0", group), key("one", "c") -> Change(wake = Some(Wake.Set(None))))))
    assert(!store.write(Map(put("one", "d", "0a", long), key("z") -> Change(expect = Some(1L)))))
    assertEquals(page(None, isReversed = false), Vector("0" -> "a ", "1" -> "b ", "2a" -> "c ", "4" -> "d "))
    assertEquals(page(group, isReversed = true), Vector("2a" -> "c ", "0" -> "a "))
    // A stream can get its rank after a check of its version, and keeps it when it gets other entries.
    assert(store.write(Map(key("stream") -> Change(expect = Some(0L)))))
    assert(store.write(Map(key("stream") -> Change(append = Vector("1"), rank = Some(Rank("1", None))))))
    assert(store.write(Map(key("stream") -> Change(append = Vector("2")), key("stream", "b") -> Change(append = Vector("1")))))
    assertEquals(store.list(key("stream").name, None, isReversed = false, None, 10), Vector(Line(key("stream").id, "1", None)))
    assert(store.write(Map.empty, remove = Set(one.name)))
    assertEquals(page(None, isReversed = false) ++ page(group, isReversed = false), Vector.empty)
  }

  test("the names and the ids can be long, even when they can't be compressed") {
    val store  = open()()
    val random = new scala.util.Random(1)
    def long() = random.alphanumeric.take(10000).mkString
    val shared = long()
    val (k, l) = (Key(s"\"${shared}1\"", s"\"$shared\""), Key(s"\"${shared}2\"", s"\"$shared\""))
    assert(store.write(Map(k -> Change(put = Some("1")), l -> Change(append = Vector("2")))))
    assertEquals(store.get(Set(k)), Map(k -> Value(1L, Some("1"))))
    assertEquals(store.read(l, 0, 10), Vector(Entry(1L, "2")))
  }

  test("a write can change many keys, all or not at all") {
    val store   = open()()
    val keys    = (1 to 1000).map(n => key("one", n.toString))
    val changes = keys.map(_ -> Change(expect = Some(0L), put = Some("1"))).toMap
    // These keys are the first and the last by name, to find a store that writes the keys in several parts and doesn't
    // undo all of them.
    val ends    = List(key("a"), key("z"))
    ends.foreach(end => assert(!store.write(changes.updated(end, Change(expect = Some(1L), put = Some("1"))))))
    assertEquals(store.get(keys.toSet ++ ends), Map.empty)
    assert(store.write(changes))
    assertEquals(store.get(keys.toSet), changes.map((key, _) => key -> Value(1L, Some("1"))))
  }

  test("a key is taken once when many nodes look for it at the same time, and changing its wake time keeps its version") {
    val connect = open()
    val store   = connect()
    val nodes   = List.fill(8)(connect())
    wake(store, one, Wake.Start)
    val claims  = runTogether(nodes.map(node => () => take(node, one)())).flatten
    assert(claims.size <= 1)
    val claim   = claims.headOption.getOrElse(takeSoon(take(store, one)()))
    assertEquals(claim, Claim(one, Value(1L, None)))
    val renewal = Map(one -> Change(expect = Some(1L), wake = Some(Wake.Set(Some(1.minute)))))
    assertEquals(nodes.take(2).map(_.write(renewal)), List(true, true))
  }

  test("several keys with different names are taken at once, up to the limit, and each one once when many nodes look for them") {
    val connect                          = open()
    val store                            = connect()
    val nodes                            = List.fill(8)(connect())
    val keys                             = List("one", "two").flatMap(name => (1 to 20).map(n => key(name, n.toString)))
    def takeAll(node: Store, limit: Int) = node.take(keys.map(_.name).toSet, 1.minute, limit)
    assert(store.write(keys.map(_ -> Change(wake = Some(Wake.Start))).toMap))
    // There are 20 keys with each name, so these have both.
    val first                            = takeAll(store, limit = 21)
    assertEquals(first.size, 21)
    val others                           = runTogether(nodes.map(node => () => takeAll(node, limit = 5)))
    assert(others.forall(_.size <= 5), others)
    val claims                           = first ++ others.flatten ++ takeAll(store, limit = 40)
    assertEquals(claims.sortBy(_.key.toString), keys.map(Claim(_, Value(1L, None))).sortBy(_.key.toString).toVector)
  }

  test("only the keys that are asked for are taken, by one node at a time, until the end of the lease") {
    val connect        = open()
    val store          = connect()
    val node           = connect()
    val (short, after) = (key("short"), key("after"))
    wake(store, one, Wake.Start)
    assertEquals(take(store, two)(), None)
    assertEquals(takeSoon(take(store, two, one)()), Claim(one, Value(1L, None)))
    assertEquals(take(node, one)(), None)
    wake(store, two, Wake.Start)
    assertEquals(takeSoon(take(node, one, two)()).key, two)
    wake(store, short, Wake.Start)
    assertEquals(takeSoon(take(store, short)(100.millis)).value.version, 1L)
    // This key is due after the end of the lease, by the clock of the store, so the lease is over once it is taken.
    wake(store, after, Wake.Set(Some(100.millis)))
    assertEquals(takeSoon(take(store, after)()).key, after)
    // The first node can still write after its lease, until the other one takes the key.
    assert(store.write(Map(short -> Change(expect = Some(1L)))))
    assertEquals(takeSoon(take(node, short)()).value.version, 2L)
    assert(!store.write(Map(short -> Change(expect = Some(1L), wake = Some(Wake.Set(None))))))
    assertEquals(take(store, short)(), None)
    assert(node.write(Map(short -> Change(expect = Some(2L), put = Some("1"), wake = Some(Wake.Set(Some(Duration.Zero)))))))
    assertEquals(takeSoon(take(store, short)()), Claim(short, Value(4L, Some("1"))))
  }

  test("a write removes the keys with one name or with several, which are then new, unless it conflicts") {
    val store                                       = open()()
    val (other, before, after)                      = (key("other"), key("a"), key("z"))
    // More than a store may remove or change at once.
    val group                                       = (1 to 120).map(n => key("group", n.toString)).toSet
    def write(remove: Key, changes: (Key, Change)*) = store.write(changes.toMap, remove = Set(remove.name))
    def fill()                                      =
      assert(store.write((group + other).map(_ -> Change(expect = Some(0L), put = Some("1"), wake = Some(Wake.Start))).toMap))
    def left                                        = store.get(group).size
    fill()
    List(before, after).foreach(at => assert(!write(key("group"), at -> Change(expect = Some(1L)), one -> Change(put = Some("1")))))
    assert(!write(key("group"), before -> Change(put = Some("1")), after -> Change(expect = Some(1L))))
    val many                                        = (1 to 120).map(n => key("one", n.toString) -> Change(expect = Some(0L), put = Some("1")))
    List(before, after).foreach(at => assert(!write(key("group"), (at -> Change(expect = Some(1L))) +: many*)))
    assertEquals((left, store.get(Set(one, before))), (120, Map.empty))
    assert(write(key("group"), before -> Change(expect = Some(0L), put = Some("1")), after -> Change(expect = Some(0L))))
    assertEquals((left, store.get(Set(before)).size), (0, 1))
    assertEquals(take(store, key("group"))(), None)
    assertEquals(store.get(Set(other)), Map(other -> Value(1L, Some("1"))))
    assert(write(other))
    fill()
    assert(write(key("group")))
    assert(write(key("group")))
    assertEquals((left, store.get(Set(other)).size), (0, 1))
    assert(write(other, many*))
    assertEquals((store.get(Set(other)), store.get(many.map(_._1).toSet).size), (Map.empty, 120))
    assert(store.write(Map(other -> Change(put = Some("1")))))
    // Many of these names have no key.
    val names                                       = group.map(_.id) + other.name + key("group").name + one.name
    assert(!store.write(Map(before -> Change(expect = Some(2L))), remove = names))
    assertEquals(store.get(Set(other)).size, 1)
    assert(store.write(Map(before -> Change(expect = Some(1L))), remove = names))
    assertEquals(store.get(group ++ many.map(_._1) + other + before).keySet, Set(before))
  }

  test("a key is taken once its wake time has come, which starting it keeps and which can be made sooner, replaced or removed") {
    val store            = open()()
    def takeOne          = take(store, one)()
    def set(time: Wake*) = time.foreach(wake(store, one, _))
    set(Wake.Advance(1.hour), Wake.Start)
    assertEquals(takeOne, None)
    set(Wake.Advance(100.millis), Wake.Start, Wake.Advance(1.hour))
    assertEquals(takeSoon(takeOne).key, one)
    set(Wake.Set(Some(Duration.Zero)), Wake.Set(Some(1.hour)))
    assertEquals(takeOne, None)
    set(Wake.Advance(Duration.Zero))
    assertEquals(takeSoon(takeOne).key, one)
    set(Wake.Set(Some(Duration.Zero)), Wake.Set(None))
    assertEquals(takeOne, None)
    // The key whose time came first isn't left behind.
    wake(store, one, Wake.Start)
    wake(store, two, Wake.Start)
    assertEquals(List.fill(2)(takeSoon(take(store, one, two)())).map(_.key).toSet, Set(one, two))
  }

  test("the lag of some names is the time since their earliest due time, which each change of the wake time keeps, sets or removes") {
    val store                                            = open()()
    val fresh                                            = key("fresh")
    def lag(keys: Key*)                                  = store.lag(keys.map(_.name).toSet)
    def set(key: Key, wakes: Wake*)                      = wakes.foreach(wake(store, key, _))
    // A lag only grows, so this looks again once, after twice the time.
    def waitFor(delay: FiniteDuration, keys: Key*): Unit = eventually(keys.forall(lag(_) >= delay), true, within = delay * 2)
    // Each lag that must be the shortest is read first, since it grows meanwhile.
    def isRecent(key: Key): Unit                         = {
      val (first, second) = (lag(key), lag(fresh))
      assert(first <= second, (first, second))
      waitFor(10.millis, key)
    }
    def isLate(key: Key): Unit                           = assert(lag(key) >= 200.millis && lag(key) < 1.hour)
    def isOnTime(key: Key): Unit                         = assertEquals(lag(key), Duration.Zero)
    // What each change does to a key that is late, and to one that has no wake time.
    val changes                                          = List[(wake: Wake, late: Key => Unit, other: Key => Unit)](
      (Wake.Start, isLate, isRecent),
      (Wake.Advance(Duration.Zero), isLate, isRecent),
      (Wake.Advance(1.hour), isLate, isOnTime),
      (Wake.Postpone(Duration.Zero), isLate, isRecent),
      (Wake.Postpone(1.hour), isLate, isOnTime),
      (Wake.Set(Some((-1).hour)), isLate, isRecent),
      (Wake.Set(Some(Duration.Zero)), isRecent, isRecent),
      (Wake.Set(Some(1.hour)), isOnTime, isOnTime),
      (Wake.Set(None), isOnTime, isOnTime)
    ).zipWithIndex.map((change, i) => (change = change, late = key(s"late $i"), other = key(s"other $i")))
    val late                                             = one :: changes.map(_.late)
    assertEquals(lag(late*), Duration.Zero)
    late.foreach(set(_, Wake.Start))
    waitFor(200.millis, late*)
    set(fresh, Wake.Start)
    changes.foreach { (change, late, other) =>
      List(late, other).foreach(set(_, change.wake))
      change.late(late)
      change.other(other)
    }

    assertEquals(takeSoon(take(store, one)()).key, one)
    set(one, Wake.Start, Wake.Advance(1.hour), Wake.Postpone(1.hour))
    assertEquals(take(store, one)(), None)
    set(one, Wake.Set(Some((-1).hour)))
    assertEquals(takeSoon(take(store, one)()).key, one)
    isLate(one)
    set(two, Wake.Advance(1.hour), Wake.Start, Wake.Postpone(Duration.Zero))
    assertEquals(takeSoon(take(store, two)()).key, two)
    isOnTime(two)
    assert(lag(two, one, fresh) >= 200.millis)
    set(two, Wake.Advance(Duration.Zero))
    isRecent(two)
    set(two, Wake.Advance((-1).hour))
    assert(lag(two) >= 1.hour)

    waitFor(200.millis, fresh)
    set(one, Wake.Set(Some((-100).millis)))
    isRecent(one)
    assert(lag(one) >= 100.millis)
    assert(store.write(Map(one -> Change(put = Some("1")))))
    assert(store.write(Map.empty, remove = Set(one.name)))
    isOnTime(one)
  }
}
