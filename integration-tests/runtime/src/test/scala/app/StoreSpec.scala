package app

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.duration.*

import puredomain.runtime.{Store, StoreFailure}
import puredomain.runtime.Store.*

abstract class StoreSpec extends RuntimeSuite {
  private def key(group: String, id: String = "a"): Key                        = Key(s"""["$group"]""", s"\"$id\"")
  private val (one, two)                                                       = (key("one"), key("two"))
  private def take(store: Store, keys: Key*)(lease: FiniteDuration = 1.minute) =
    store.take(keys.map(_.group).toSet, lease, limit = 1).headOption
  private def schedule(store: Store, key: Key, changes: Schedule*): Unit       =
    changes.foreach(change => assert(store.write(schedule = Map(key -> change))))
  private def texts(store: Store, keys: Key*)                                  = store.get(keys.toSet).map((key, row) => key -> row.text)

  private val now: Schedule   = Schedule.Wake(Duration.Zero)
  private val never: Schedule = Schedule.Set(None)

  // The store guarantees eventual delivery without a deadline, so allow repeated takes.
  private def takeSoon(take: => Option[(Key, Row)]): (Key, Row) =
    Iterator.fill(500)(take.orElse { Thread.sleep(10); None }).flatten.nextOption().getOrElse(fail("nothing was taken"))

  test("many nodes can connect to a new store at the same time") {
    val connect = open()
    val writes  = runTogether(List.fill(8)(() => connect().write(expect = Map(one -> 0L), put = Map(one -> "1"))))
    assertEquals(writes.count(identity), 1)
  }

  test("writes to the same rows at the same time only conflict when they expect another version") {
    val connect = open()
    val nodes   = List.fill(8)(connect())
    def write() =
      runTogether(nodes.map(node => () => node.write(put = Map(one -> "1"), remove = Set(key("other")), schedule = Map(two -> now)))).distinct
    assertEquals(write(), List(true))
    nodes.foreach(node => assertEquals(node.get(Set(one, two)), Map(one -> Row(8L, "1"), two -> Row(1L, ""))))
    assertEquals(runTogether(nodes.map(node => () => node.write(expect = Map(one -> 8L), put = Map(one -> "2")))).count(identity), 1)
    assertEquals(nodes.map(_.get(Set(one))).distinct, List(Map(one -> Row(9L, "2"))))
  }

  test("a write checks all the versions that it expects before it changes anything") {
    val store                           = open()()
    // Put changes on both sides of the conflict to catch partial writes.
    val (first, last)                   = (key("a"), key("z"))
    val before                          = Map(first -> Row(1L, "1"), one -> Row(1L, "1"), last -> Row(1L, "1"))
    assert(store.write(put = before.keySet.map(_ -> "1").toMap))
    def isRefused(expect: (Key, Long)*) =
      !store.write(expect.toMap, put = Map(one -> "2", two -> "2"), remove = Set(last), schedule = Map(key("other") -> now, first -> now))
    assert(isRefused(first -> 2L))
    assert(isRefused(one -> 2L))
    assert(isRefused(one -> 0L))
    assert(isRefused(two -> 1L))
    assert(isRefused(last -> 2L))
    assert(isRefused(two -> 0L, last -> 2L))
    assert(isRefused(one -> 1L, key("missing") -> 1L))
    assert(isRefused(one -> 1L, key("zz") -> 1L))
    assertEquals(store.get(Set(first, one, two, last, key("other"))), before)
    assertEquals(take(store, first, one, two, key("other"))(), None)
    assert(!isRefused(first -> 1L, one -> 1L, two -> 0L, last -> 1L))
    assertEquals(
      store.get(Set(first, one, two, last, key("other"))),
      Map(first -> Row(1L, "1"), one -> Row(2L, "2"), two -> Row(1L, "2"), key("other") -> Row(1L, ""))
    )
    assert(store.write(expect = Map(one -> 2L)))
    assert(!store.write(expect = Map(one -> 1L)))
    assert(store.write())
    def change(expect: (Key, Long)*)    = store.write(expect.toMap, put = expect.map((key, _) => key -> "3").toMap, schedule = Map(first -> now))
    assert(!change(first -> 1L, one -> 1L))
    assert(!change(first -> 1L, one -> 2L, two -> 0L))
    assertEquals(store.get(Set(first, one, two)), Map(first -> Row(1L, "1"), one -> Row(2L, "2"), two -> Row(1L, "2")))
    assert(change(first -> 1L, one -> 2L, last -> 0L))
    assertEquals(store.get(Set(first, one, last)), Map(first -> Row(2L, "3"), one -> Row(3L, "3"), last -> Row(1L, "3")))
  }

  test("a put adds 1 to the version and keeps the times, and a change of the times keeps the text and the version") {
    val store = open()()
    schedule(store, one, now)
    assertEquals(store.get(Set(one)), Map(one -> Row(1L, "")))
    assert(store.write(put = Map(one -> "1", two -> "2"), schedule = Map(two -> now)))
    assertEquals(store.get(Set(one, two)), Map(one -> Row(2L, "1"), two -> Row(1L, "2")))
    assertEquals(takeSoon(take(store, one)()), one -> Row(3L, "1"))
    assert(store.write(put = Map(one -> "3")))
    assertEquals(take(store, one)(), None)
    schedule(store, two, Schedule.Wake(1.hour), Schedule.Hold(1.hour), Schedule.Set(Some(Duration.Zero)))
    assertEquals(store.get(Set(one, two)), Map(one -> Row(4L, "3"), two -> Row(1L, "2")))
    assert(store.write(put = Map(two -> "4")))
    assertEquals(takeSoon(take(store, two)()), two -> Row(3L, "4"))
  }

  test("a row that is removed leaves nothing, and removing one that is missing does nothing") {
    val store = open()()
    assert(store.write(put = Map(one -> "1", two -> "1"), schedule = Map(one -> now)))
    assert(store.write(remove = Set(one, key("missing"))))
    assertEquals(store.get(Set(one, key("missing"))), Map.empty)
    assertEquals((take(store, one)(), store.lag(Set(one.group))), (None, Duration.Zero))
    assert(store.write(remove = Set(one)))
    assert(store.write(expect = Map(one -> 0L), put = Map(one -> "2")))
    assertEquals(store.get(Set(one)), Map(one -> Row(1L, "2")))
    assertEquals(take(store, one)(), None)
    assert(!store.write(expect = Map(two -> 2L), remove = Set(two)))
    assert(store.write(expect = Map(two -> 1L), remove = Set(two, one)))
    assertEquals(store.get(Set(one, two)), Map.empty)
  }

  test("rows with the same group or the same id are separate, and their texts are kept as they are") {
    val store = open()()
    val rows  = Map(
      one              -> "",
      key("one", "b")  -> "[ \"\\u0000\" ]\n\t'%s' ? ",
      key("two", "a")  -> "é 日本 😀",
      key("on", "e\"") -> "\\",
      key("%", "_")    -> "3",
      Key("o", "ne")   -> "4",
      Key("on", "e")   -> "5"
    )
    assert(store.write(put = rows))
    assertEquals(texts(store, (rows.keys.toSeq :+ key("one", "c"))*), rows)
    assertEquals(store.get(Set.empty), Map.empty)
  }

  test("a group is listed a page at a time in both orders, which are those of the characters of the ids") {
    val store                                                                             = open()()
    // These ids distinguish ASCII ordering from locale-sensitive collation.
    val ids                                                                               = Vector(" ", "\"b", "#", "-", "0", "00", "10", "9", "A", "B", "[", "_", "a", "a b", "aB", "ab", "b", "{", "~")
    val group                                                                             = one.group
    def list(isReversed: Boolean = false, after: Option[String] = None, limit: Int = 100) = store.list(group, after, isReversed, limit).map(_._1)
    assert(store.write(put = ids.reverse.map(id => Key(group, id) -> id).toMap ++ Map(key("on") -> "1", key("one1") -> "1", two -> "1")))
    assertEquals(store.list(group, None, isReversed = false, 100), ids.map(id => (id, Row(1L, id))))
    assertEquals(list(isReversed = true), ids.reverse)
    assertEquals(list(limit = 3), ids.take(3))
    assertEquals(list(after = Some("9"), limit = 3), Vector("A", "B", "["))
    assertEquals(list(isReversed = true, after = Some("9"), limit = 3), Vector("10", "00", "0"))
    assertEquals(list(after = Some("9a"), limit = 2), Vector("A", "B"))
    assertEquals(list(isReversed = true, after = Some("9a"), limit = 2), Vector("9", "10"))
    assertEquals(list(after = Some("~")) ++ list(isReversed = true, after = Some(" ")), Vector.empty)
    assertEquals(list(limit = 0), Vector.empty)
    assertEquals(list(limit = Int.MaxValue).size, ids.size)
    assert(store.write(remove = Set(Key(group, "A"))))
    assertEquals(list(after = Some("9"), limit = 2), Vector("B", "["))
    assertEquals(store.list(key("missing").group, None, isReversed = false, 10), Vector.empty)
  }

  test("a group and an id can have 500 characters, even when they can't be compressed") {
    val store  = open()()
    val random = new scala.util.Random(1)
    val shared = List.fill(499)(random.between(' '.toInt, '~' + 1).toChar).mkString
    val keys   = for {
      group <- List("1", "2")
      id    <- List("1", "2")
    } yield Key(shared + group, shared + id)
    assert(store.write(put = keys.map(key => key -> key.id).toMap, schedule = keys.map(_ -> now).toMap))
    assertEquals(texts(store, keys*), keys.map(key => key -> key.id).toMap)
    assertEquals(store.list(shared + "1", Some(shared), isReversed = false, 10).map(_._1), Vector(shared + "1", shared + "2"))
    assertEquals(List.fill(4)(takeSoon(take(store, keys*)())).map(_._1).toSet, keys.toSet)
  }

  test("a write can change, check and remove many rows, all or not at all") {
    val store       = open()()
    val keys        = (1 to 120).map(n => key("one", n.toString))
    val put         = keys.map(_ -> "1").toMap
    val expect      = keys.map(_ -> 0L).toMap
    // Force a write spanning multiple batches to check that a conflict rolls back all of them.
    val ends        = List(key("a"), key("z"))
    def left: Int   = store.get(keys.toSet ++ ends).size
    ends.foreach(end => assert(!store.write(expect + (end -> 1L), put)))
    assertEquals(left, 0)
    assert(store.write(expect, put))
    assert(store.write(put = ends.map(_ -> "1").toMap))
    ends.foreach(end => assert(!store.write(expect = Map(end -> 2L), remove = keys.toSet)))
    ends.foreach(end => assert(!store.write(expect = keys.map(_ -> 1L).toMap + (end -> 2L), remove = keys.toSet)))
    assertEquals(left, 122)
    val (some, all) = (keys.take(60).toSet, keys.map(key => Key(key.id, key.id)))
    assert(store.write(put = all.map(_ -> "1").toMap))
    assert(!store.write(expect = Map(ends.last -> 2L), remove = some ++ all))
    assertEquals((left, store.get(all.toSet).size), (122, 120))
    assert(store.write(expect = Map(ends.head -> 1L), put = Map(ends.head -> "2"), remove = some ++ all))
    assertEquals((left, store.get(all.toSet).size), (62, 0))
    assert(store.write(expect = keys.drop(60).map(_ -> 1L).toMap, remove = keys.drop(60).toSet))
    assertEquals(left, 2)
  }

  test("rows of several groups are taken at once, up to the limit, and each one once when many nodes look for them") {
    val connect                          = open()
    val store                            = connect()
    val nodes                            = List.fill(8)(connect())
    val keys                             = List("one", "two").flatMap(group => (1 to 20).map(n => key(group, n.toString)))
    def takeAll(node: Store, limit: Int) = node.take(keys.map(_.group).toSet, 1.minute, limit)
    assert(store.write(schedule = (key("other") :: keys).map(_ -> now).toMap))
    // Each group has 20 rows, so these have both.
    val first                            = takeAll(store, limit = 21)
    assertEquals(first.size, 21)
    val others                           = runTogether(nodes.map(node => () => takeAll(node, limit = 5)))
    assert(others.forall(_.size <= 5), others)
    val claims                           = first ++ others.flatten ++ takeAll(store, limit = 40)
    assertEquals(claims.sortBy(_._1.toString), keys.map(_ -> Row(2L, "")).sortBy(_._1.toString).toVector)
    assertEquals(store.take(Set.empty, 1.minute, limit = 10), Vector.empty)
  }

  test("a row is held until the end of the lease, and its version then tells who took it last") {
    val connect                      = open()
    val (store, node)                = (connect(), connect())
    val (short, after)               = (key("short"), key("after"))
    schedule(store, short, now)
    assertEquals(takeSoon(take(store, short)(100.millis)), short -> Row(2L, ""))
    // This row is due after the end of the lease, by the clock of the store, so the lease is over once it is taken.
    schedule(store, after, Schedule.Set(Some(100.millis)))
    assertEquals(takeSoon(take(store, after)())._1, after)
    // The first node can still take a new lease after its own, until the other one takes the row.
    def renew(lease: FiniteDuration) = store.write(expect = Map(short -> 2L), schedule = Map(short -> Schedule.Hold(lease)))
    assert(renew(1.hour))
    assertEquals(take(node, short)(), None)
    assert(renew(Duration.Zero))
    assertEquals(takeSoon(take(node, short)()), short            -> Row(3L, ""))
    assert(!renew(Duration.Zero))
    assertEquals(take(store, short)(), None)
    assert(node.write(expect = Map(short -> 3L), put = Map(short -> "1"), schedule = Map(short -> Schedule.Set(Some(Duration.Zero)))))
    assertEquals(takeSoon(take(store, short)()), short           -> Row(5L, "1"))
  }

  test("a row that nobody holds is taken once it is due, which Wake only makes earlier and Set later") {
    val store                   = open()()
    def takeOne                 = take(store, one)().map(_._1)
    def set(changes: Schedule*) = schedule(store, one, changes*)
    def isTaken(): Unit         = assertEquals(takeSoon(take(store, one)())._1, one)
    set(Schedule.Wake(1.hour), Schedule.Wake(2.hours))
    assertEquals(takeOne, None)
    set(Schedule.Wake(50.millis), Schedule.Wake(1.hour))
    isTaken()
    set(now, Schedule.Wake((-1).hour))
    assertEquals(takeOne, None)
    set(Schedule.Hold(Duration.Zero))
    isTaken()
    set(Schedule.Hold((-1).hour))
    isTaken()
    set(Schedule.Set(Some((-1).hour)))
    isTaken()
    set(Schedule.Set(Some(1.hour)), Schedule.Set(Some(Duration.Zero)), Schedule.Hold(Duration.Zero))
    assertEquals(takeOne, None)
    set(now)
    isTaken()
    set(Schedule.Hold(Duration.Zero), never, Schedule.Hold(Duration.Zero))
    assertEquals(takeOne, None)
    set(now, Schedule.Hold(1.hour), now)
    assertEquals(takeOne, None)
    set(Schedule.Hold(50.millis))
    isTaken()
    set(never, Schedule.Hold(1.hour), now)
    assertEquals(takeOne, None)
    val last                    = key("last")
    schedule(store, two, never)
    schedule(store, last, Schedule.Hold(1.hour), now)
    assertEquals(store.get(Set(two, last)), Map(two -> Row(1L, ""), last -> Row(1L, "")))
    assertEquals(take(store, two, last)(), None)
  }

  test("a row that is always late doesn't hold the others back, of its group or of another one") {
    val store  = open()()
    val late   = Map(one -> 3.minutes, key("one", "b") -> 2.minutes, two -> 1.minute)
    late.foreach((key, time) => schedule(store, key, Schedule.Wake(-time)))
    // A store can find the same row several times before the other ones.
    val claims = Iterator.continually {
      val key = takeSoon(take(store, one, two)())._1
      schedule(store, key, Schedule.Set(Some((-1).hour)))
      key
    }
    assert(claims.take(100).scanLeft(Set.empty[Key])(_ + _).contains(late.keySet))
  }

  test("the lag of some groups is the time since their earliest due time, even if the row is held") {
    val store                                             = open()()
    def lag(keys: Key*)                                   = store.lag(keys.map(_.group).toSet)
    def isAbout(key: Key, expected: FiniteDuration): Unit = assert(lag(key) >= expected && lag(key) < expected + 1.minute, lag(key))
    val changes                                           = List[(change: Schedule, late: FiniteDuration, other: FiniteDuration)](
      (now, 10.minutes, 0.minutes),
      (Schedule.Wake(1.hour), 10.minutes, 0.minutes),
      (Schedule.Wake((-1).hour), 1.hour, 1.hour),
      (Schedule.Hold(Duration.Zero), 10.minutes, 0.minutes),
      (Schedule.Hold(1.hour), 10.minutes, 0.minutes),
      (Schedule.Set(Some((-5).minutes)), 5.minutes, 5.minutes),
      (Schedule.Set(Some((-1).hour)), 10.minutes, 1.hour),
      (Schedule.Set(Some(1.hour)), 0.minutes, 0.minutes),
      (never, 0.minutes, 0.minutes)
    )
    assertEquals(lag(one, two), Duration.Zero)
    changes.zipWithIndex.foreach {
      case ((change, late, other), i) =>
        val (lateKey, otherKey) = (key(s"late $i"), key(s"other $i"))
        assert(store.write(put = Map(otherKey -> "")))
        schedule(store, lateKey, Schedule.Wake((-10).minutes), change)
        schedule(store, otherKey, change)
        isAbout(lateKey, late)
        isAbout(otherKey, other)
    }
    schedule(store, one, Schedule.Wake((-10).minutes))
    schedule(store, two, Schedule.Wake((-5).minutes))
    isAbout(two, 5.minutes)
    assert(lag(one, two, key("missing")) >= 10.minutes)
    val earliest                                          = key("one", "b")
    schedule(store, earliest, Schedule.Wake((-20).minutes))
    assertEquals(List.fill(2)(takeSoon(take(store, one)())._1).toSet, Set(one, earliest))
    isAbout(one, 20.minutes)
    schedule(store, earliest, never)
    isAbout(one, 10.minutes)
    assertEquals(store.lag(Set.empty), Duration.Zero)
  }

  test("a call that is interrupted ends, done or as a failure of the store, which works afterwards") {
    val store = open()()
    val calls = List[() => Any](
      () => store.get(Set(one)),
      () => store.list(one.group, None, isReversed = false, 10),
      () => store.write(put = Map(one -> "1"), schedule = Map(one -> now)),
      () => store.take(Set(one.group), Duration.Zero, limit = 1),
      () => store.lag(Set(one.group))
    )
    calls.foreach { call =>
      val (isStarted, isOver) = (new CountDownLatch(1), new AtomicBoolean(false))
      val (thread, end)       = start {
        try
          while (!isOver.get) {
            call(): Unit
            isStarted.countDown()
          }
        catch { case StoreFailure(_) => () }
      }
      assert(isStarted.await(10, SECONDS))
      thread.interrupt()
      isOver.set(true)
      end.get(10, SECONDS)
      assert(store.write(put = Map(two -> "2")))
      assertEquals(texts(store, two), Map(two -> "2"))
    }
  }
}
