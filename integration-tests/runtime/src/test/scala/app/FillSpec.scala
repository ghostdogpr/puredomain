package app

import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicLong}

import scala.concurrent.duration.DurationInt
import scala.util.chaining.*

import fixtures.Points

import puredomain.{Model, Subscriber, View}
import puredomain.runtime.*

// The views that are filled from the states of an aggregate that keeps no history.
abstract class FillSpec extends RuntimeSuite {
  import Bill.Command.{Order, Pay}
  import FillSpec.*
  import WatchedStore.Call

  // Whether the last write of `node` has entries for a view that it may not know.
  private def isWritingForView(node: WatchedStore): Boolean = node.keysOfWrites.last.exists(WatchedStore.isOf(_, "delivery"))

  // Sends commands through a node, whatever the views of its model are.
  final private class Till(send: (String, Bill.Command[Nothing, Int]) => Unit) {
    def order(guests: String*): Unit            = guests.foreach(send(_, Order))
    def pay(guest: String, amounts: Int*): Unit = amounts.foreach(amount => send(guest, Pay(amount)))
  }

  private def tillOf[W <: Subscriber](node: Runtime[? <: Model[Bill.type, W]]): Till =
    new Till((guest, command) => node.send(Bill(guest, command)): Unit)

  private def order[W <: Subscriber](node: Runtime[? <: Model[Bill.type, W]], guests: String*): Unit = tillOf(node).order(guests*)

  private def pay[W <: Subscriber](node: Runtime[? <: Model[Bill.type, W]], guest: String, amounts: Int*): Unit = tillOf(node).pay(guest, amounts*)

  // A node that ran before the view was added, or that is still running since. It only sends commands.
  private def openOlder(store: WatchedStore) = Runtime(Restaurant, store.node()).tap(_.close())

  // Makes the background work of `store` wait, so that no view is filled before the gate is open.
  private def holdFills(store: WatchedStore): Gate = new Gate().tap(gate => store.before = { case Call.Take => gate.pass() })

  test("a view that is added to a model gets the state of each instance once, then its later events, and can't be read before") {
    val store  = newStore()
    val before = openOlder(store)
    order(before, "ann", "bob")
    pay(before, "ann", 1, 2)
    val gate   = holdFills(store)
    val after  = Runtime(Diner, store)
    useRuntimes(after) {
      assertEquals(intercept[RebuildInProgress](after.read(Visits("ann"))).view, "Visits")
      gate.open()
      eventually(filled(after.read(Visits("ann"))), Some(List("had 1 items and paid 3")))
      pay(after, "ann", 4)
      eventually(after.read(Visits("ann")), List("had 1 items and paid 3", "paid 4"))
      assertEquals(after.read(Visits("bob")), List("had 1 items and paid 0"))
      eventually(filled(after.read(Income("ann")) -> after.read(Income("all"))), Some((7, 7)))
      store.endHour()
      pay(after, "bob", 5)
      eventually(after.read(Visits("bob")), List("had 1 items and paid 0", "paid 5"))
    }
    val again  = Runtime(Diner, store.node())
    useRuntimes(again)(assertEquals(again.read(Visits("ann")), List("had 1 items and paid 3", "paid 4")))
  }

  for (isOlder <- List(false, true)) {
    val sender = if (isOlder) "a node that doesn't know the view" else "a node that knows the view"

    def openSender[W <: Subscriber](store: WatchedStore, newer: Runtime[? <: Model[Bill.type, W]]) =
      if (isOlder) tillOf(openOlder(store)) else tillOf(newer)

    test(s"what $sender does before the fill reaches an instance goes through `on`, even for a new instance whose first commands emit nothing") {
      val store = newStore()
      pay(openOlder(store), "ann", 1, 2)
      val gate  = holdFills(store)
      val newer = Runtime(Diner, store)
      useRuntimes(newer) {
        val sender = openSender(store, newer)
        sender.order("ann", "bob", "cat", "bob")
        sender.pay("ann", 4, 5)
        gate.open()
        eventually(filled(newer.read(Visits("ann"))), Some(List("had 0 items and paid 3", "paid 4", "paid 5")))
        eventually(filled(newer.read(Income("ann")) -> newer.read(Income("all"))), Some((12, 12)))
        sender.order("dan")
        store.endHour()
        sender.pay("bob", 1)
        eventually(newer.read(Visits("bob")), List("paid 1"))
        // The second pass has gone through all of them once it has found the last one.
        List("cat", "dan").foreach(guest => pay(newer, guest, 2))
        eventually(List("cat", "dan").map(guest => newer.read(Visits(guest))), List(List("paid 2"), List("paid 2")))
      }
    }
  }

  test("a node that doesn't know the view, and has kept an instance in its cache, alive or deleted, passes its next event to the view") {
    val store  = newStore()
    // Two of them, since one that knows about the view from an instance passes the events of the other too.
    val (a, b) = (openOlder(store), openOlder(store))
    pay(a, "ann", 1)
    pay(b, "bob", 1)
    b.delete(Bill, "bob")
    val newer  = Runtime(Diner, store)
    useRuntimes(newer) {
      eventually(filled(newer.read(Visits("ann")) -> newer.read(Visits("bob"))), Some((List("had 0 items and paid 1"), Nil)))
      pay(a, "ann", 2)
      pay(b, "bob", 2)
      eventually(newer.read(Visits("ann")) -> newer.read(Visits("bob")), (List("had 0 items and paid 1", "paid 2"), List("paid 2")))
    }
  }

  test("a node that doesn't know the view passes the events of all its instances to it once it has read any of them since the view was added") {
    val store = newStore()
    val older = openOlder(store)
    pay(older, "ann", 1)
    val gate  = holdFills(store)
    val newer = Runtime(Diner, store)
    useRuntimes(newer) {
      order(older, "bob")
      pay(older, "ann", 2)
      gate.open()
      eventually(filled(newer.read(Visits("ann"))), Some(List("had 0 items and paid 1", "paid 2")))
    }
  }

  test("an instance whose first write was in flight when the view was added is filled before its next event, or an hour later") {
    val store          = newStore()
    val (older, late)  = (openOlder(store), store.node())
    val (gate, sender) = (new Gate(2), Runtime(Restaurant, late).tap(_.close()))
    late.before = { case Call.Write => gate.pass() }
    val writes         = List("bob", "cat").map(guest => start(order(sender, guest)).result)
    gate.waitUntilReached()
    order(older, "ann")
    assertEquals(late.calls { case Call.Write => }, 2)
    val newer          = Runtime(Diner, store)
    useRuntimes(newer) {
      eventually(filled(newer.read(Visits("ann"))), Some(List("had 1 items and paid 0")))
      gate.open()
      writes.foreach(_.get(10, SECONDS))
      assertEquals(List("bob", "cat").map(guest => newer.read(Visits(guest))), List(Nil, Nil))
      pay(older, "bob", 1)
      eventually(newer.read(Visits("bob")), List("had 1 items and paid 0", "paid 1"))
      store.endHour()
      eventually(newer.read(Visits("cat")), List("had 1 items and paid 0"))
    }
  }

  test("a fill that a runtime leaves in the middle goes on in another one, and fills the view with each instance once") {
    val store  = newStore()
    // A pass goes through 100 instances at a time.
    val guests = (1 to 150).map(n => s"guest $n")
    val before = openOlder(store)
    guests.foreach(pay(before, _, 1))
    val (a, b) = (store.node(), store.node())
    val model  = Model(Bill)(Income)
    crashAfter(120, a)(Runtime(model, a))
    val after  = Runtime(model, b)
    useRuntimes(after) {
      eventually(filled(after.read(Income("all"))), Some(150))
      assertEquals(guests.map(guest => after.read(Income(guest))).distinct, Vector(1))
      // One looks for instances before the fill. There are two pages, and only the one that `a` left in the middle is read again.
      val lists = List(a, b).map(_.calls { case Call.List => })
      assert(lists.sum <= 4, lists)
    }
  }

  test("a fill ends even if instances are created faster than it goes through them") {
    val store              = newStore()
    val older              = openOlder(store)
    val count              = new AtomicInteger
    // As many as a pass goes through at a time.
    def openTables(): Unit = List.fill(100)(count.incrementAndGet()).foreach(n => order(older, s"guest $n"))
    openTables()
    store.before = { case Call.List => openTables() }
    val newer              = Runtime(Model(Bill)(Visits), store)
    useRuntimes(newer)(eventually(filled(newer.read(Visits("guest 1"))), Some(List("had 1 items and paid 0"))))
  }

  test("a command that changes an instance while a fill saves it isn't lost") {
    val store   = newStore()
    pay(openOlder(store), "ann", 1)
    val sender  = openOlder(store)
    val isFirst = new AtomicBoolean(true)
    store.before = { case Call.Write if isFirst.getAndSet(false) => pay(sender, "ann", 2) }
    val newer   = Runtime(Model(Bill)(Visits), store)
    useRuntimes(newer) {
      eventually(filled(newer.read(Visits("ann"))), Some(List("had 0 items and paid 1", "paid 2")))
      assert(!isFirst.get)
      assertEquals(newer.send(Bill("ann", Pay(4))), 7)
    }
  }

  test("no command that several nodes send during a fill is lost or counted twice, even if some don't know the view") {
    val store  = newStore()
    val guests = (1 to 20).map(n => s"guest $n").toList
    val before = openOlder(store)
    guests.foreach(pay(before, _, 1, 2))
    val nodes  = List.fill(4)(store.node())
    val gate   = new Gate
    nodes.foreach(_.before = { case Call.Take => gate.pass() })
    val older  = nodes.take(2).map(Runtime(Restaurant, _))
    // They have the instances in their caches.
    older.foreach(node => guests.foreach(pay(node, _, 3)))
    val newer  = nodes.drop(2).map(Runtime(Diner, _))
    val tills  = older.map(tillOf(_)) ++ newer.map(tillOf(_))
    useRuntimes((older ++ newer)*) {
      val sends                = tills.map(till =>
        () =>
          for {
            n     <- 1 to 5
            guest <- guests :+ "new"
          } till.pay(guest, n)
      )
      runTogether(sends :+ (() => gate.open())): Unit
      val reader               = newer(0)
      eventually(filled(reader.read(Income("all"))), Some(20 * 69 + 60))
      eventually(filled(guests.map(guest => reader.read(Income(guest))).distinct), Some(List(69)))
      // What the state had, plus the later events.
      def total(guest: String) = reader.read(Visits(guest)) match {
        case s"had 0 items and paid $paid" :: later => paid.toInt + later.map(_.stripPrefix("paid ").toInt).sum
        case other                                  => fail(s"$guest: $other")
      }
      eventually(filled(guests.map(total).distinct), Some(List(69)))
      eventually(reader.read(Visits("new")).groupMapReduce(identity)(_ => 1)(_ + _), (1 to 5).map(n => s"paid $n" -> 4).toMap)
    }
  }

  test("the commands on two instances write no key in common while a view is being filled") {
    val store = newStore()
    val older = openOlder(store)
    order(older, "ann", "bob")
    val gate  = holdFills(store)
    useRuntimes(Runtime(Diner, store)) {
      val nodes = List.fill(2)(store.node())
      nodes.zip(List("ann", "bob")).foreach((node, guest) => pay(Runtime(Restaurant, node).tap(_.close()), guest, 1))
      val keys  = nodes.map(_.keysOfWrites.flatten.toSet)
      gate.open()
      assert(keys.forall(_.nonEmpty))
      assertEquals(keys(0) & keys(1), Set.empty)
    }
  }

  test("the keys that a fill gives are listed by when their instance was first saved, among those of the other events") {
    val (store, time)                        = (newStore(), new AtomicLong)
    val older                                = Runtime.withClock(() => time.get)(Restaurant, store.node()).tap(_.close())
    def payAt(at: Long, guest: String): Unit = {
      time.set(at)
      pay(older, guest, 1)
    }
    List("dan", "bob", "cat", "dan").zipWithIndex.foreach((guest, i) => payAt(i + 1, guest))
    val newer                                = Runtime.withClock(() => time.get)(Model(Bill)(Payers), store)
    useRuntimes(newer) {
      eventually(filled(newer.read(Payers.oldest(10)).values), Some(Vector("dan" -> 2, "bob" -> 1, "cat" -> 1)))
      payAt(5, "ann")
      payAt(6, "bob")
      eventually(newer.read(Payers.newest(10)).values, Vector("ann" -> 1, "cat" -> 1, "bob" -> 2, "dan" -> 2))
    }
  }

  test("a node that doesn't know the view stops writing for it after two hours, even if the view was removed before its fill was over") {
    val (store, time) = (newStore(), new AtomicLong)
    Runtime.withClock(() => time.get)(Diner, store).close()
    val node          = store.node()
    val older         = Runtime.withClock(() => time.get)(Restaurant, node).tap(_.close())
    order(older, "ann")
    assert(isWritingForView(node))
    time.set(2.hours.toMillis)
    order(older, "ann")
    assert(!isWritingForView(node))
  }

  test("an instance that is deleted during a fill first gives its state and its last events, and one that was deleted before gives nothing") {
    val store = newStore()
    val older = openOlder(store)
    order(older, "ann", "bob", "cat")
    older.delete(Bill, "cat")
    val gate  = holdFills(store)
    val newer = Runtime(Diner, store)
    useRuntimes(newer) {
      pay(openOlder(store), "bob", 1)
      List("ann", "bob").foreach(newer.delete(Bill, _))
      gate.open()
      eventually(
        filled(List("ann", "bob", "cat").map(guest => newer.read(Visits(guest)))),
        Some(List(List("had 1 items and paid 0"), List("had 1 items and paid 0", "paid 1"), Nil))
      )
      // They are new now.
      pay(newer, "ann", 2)
      eventually(newer.read(Visits("ann")), List("had 1 items and paid 0", "paid 2"))
    }
  }

  test("an instance that is deleted long after a fill gives nothing if it emitted no event") {
    val store = newStore()
    val newer = Runtime(Model(Bill)(Visits), store)
    useRuntimes(newer) {
      // It is closed before there is any work, or it could keep the lease of the second pass.
      val node   = store.node()
      val sender = Runtime(Model(Bill)(Visits), node).tap(_.close())
      store.endHour()
      // The view has left the store once a command writes nothing for it.
      eventually({ order(sender, s"guest ${node.keysOfWrites.size}"); isWritingForView(node) }, false)
      order(sender, "ann")
      newer.delete(Bill, "ann")
      assertEquals(newer.read(Visits("ann")), Nil)
    }
  }

  test("a view can be filled from both states and histories") {
    val store  = newStore()
    val before = Runtime(Model(Bill, Points), store.node()).tap(_.close())
    before.send(Bill("ann", Pay(1))): Unit
    before.send(Points("ann", Points.Command.Earn(2))): Unit
    val after  = Runtime(Model(Bill, Points)(Loyal), store)
    useRuntimes(after) {
      eventually(filled(after.read(Loyal("ann"))), Some(12))
      after.send(Bill("ann", Pay(1))): Unit
      after.send(Points("ann", Points.Command.Earn(2))): Unit
      eventually(after.read(Loyal("ann")), 24)
    }
  }

  test("a raised version of a view is filled from the states, and gets the events of a runtime of the older one") {
    val store = newStore()
    val older = Runtime(Model(Bill)(Payers), store.node())
    useRuntimes(older) {
      pay(older, "ann", 1, 2)
      val newer = Runtime(Newer.Model, store)
      useRuntimes(newer) {
        eventually(filled(newer.read(Newer.Payers("ann"))), Some(30))
        pay(older, "ann", 4)
        eventually((newer.read(Newer.Payers("ann")), older.read(Payers("ann"))), (70, 3))
      }
    }
  }

  test("a view without a `fill` can't be added once there are instances, and nothing prevents it from running before or from starting again") {
    val store = newStore()
    val older = openOlder(store)
    order(older, "ann")
    val model = Model(Bill)(Payers, WithoutFill)
    assertNoDiff(
      intercept[IllegalArgumentException](Runtime(model, store)).getMessage,
      """|WithoutFill is new and reads Bill, which already has instances but keeps no history.
         |Add a fill to WithoutFill that says what they give.
         |""".stripMargin
    )
    older.delete(Bill, "ann")
    val first = Runtime(model, store.node())
    useRuntimes(first) {
      eventually(filled(first.read(WithoutFill("ann"))), Some(0))
      // The older node passes its events to this view too.
      pay(older, "bob", 1)
      eventually(first.read(WithoutFill("bob")), 1)
    }
    val again = Runtime(model, store.node())
    useRuntimes(again)(assertEquals(again.read(WithoutFill("bob")), 1))
  }

  test("a view without a `fill` can be added by two runtimes at the same time, even if one of them creates an instance first") {
    val store   = newStore()
    val model   = Model(Bill)(WithoutFill)
    val isFirst = new AtomicBoolean(true)
    store.before = { case Call.List if isFirst.getAndSet(false) => pay(Runtime(model, store.node()).tap(_.close()), "ann", 1) }
    val node    = Runtime(model, store)
    useRuntimes(node)(eventually(node.read(WithoutFill("ann")), 1))
  }
}

object FillSpec {
  val Diner = Model(Bill)(Income, Visits)

  // How often each guest has paid. A state only tells whether they have.
  object Payers extends View[String, Int] {
    def initial = 0

    override val fill = fromState(Bill) { case (guest, bill) if bill.paid > 0 => at(guest)(_ + bill.paid) }

    val on = from(Bill) { case (guest, Bill.Event.Paid(_)) => at(guest)(_ + 1) }
  }

  object Newer {
    object Payers extends View[String, Int] {
      override val version = 2

      def initial = 0

      override val fill = fromState(Bill) { case (guest, bill) => at(guest)(_ + bill.paid * 10) }

      val on = from(Bill) { case (guest, Bill.Event.Paid(amount)) => at(guest)(_ + amount * 10) }
    }
    val Model = puredomain.Model(Bill)(Payers)
  }

  object Loyal extends View[String, Int] {
    def initial = 0

    override val fill = Newer.Payers.fill

    val on = Newer.Payers.on orElse from(Points) { case (guest, Points.Event.Earned(points)) => at(guest)(_ + points) }
  }

  object WithoutFill extends View[String, Int] {
    def initial = 0

    val on = from(Bill) { case (guest, Bill.Event.Paid(amount)) => at(guest)(_ + amount) }
  }
}
