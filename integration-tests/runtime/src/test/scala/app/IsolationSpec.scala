package app

import java.io.IOException
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch}
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*
import scala.util.chaining.*

import fixtures.{Earnings, Points}

import puredomain.{CallKey, Duration, Model, Policy, Retries}
import puredomain.runtime.*

class IsolationSpec extends RuntimeSuite with InMemory {
  import WatchedStore.Call

  final private class FakeCarrier(wait: => Unit = ()) extends Carrier {
    private val calls   = new ConcurrentLinkedQueue[String]
    private val running = new AtomicInteger
    val mostAtOnce      = new AtomicInteger

    def ship(parcel: String)(using CallKey): Unit = {
      calls.add(parcel): Unit
      mostAtOnce.accumulateAndGet(running.incrementAndGet(), _.max(_)): Unit
      try wait
      finally running.decrementAndGet(): Unit
    }

    def parcels: List[String] = calls.asScala.toList
  }

  final private class FakeMailbox extends Mailbox {
    private val calls = new ConcurrentLinkedQueue[String]

    def write(parcel: String)(using CallKey): Unit = calls.add(parcel): Unit

    def parcels: List[String] = calls.asScala.toList
  }

  private def send(parcels: Runtime[Parcels.type], id: String, deadline: Duration = puredomain.seconds(0)): Unit =
    parcels.send(Parcel(id, Parcel.Command.Send(deadline)))

  test("a slow policy doesn't delay the views, the deadlines or the other policies, of its instance and of others") {
    val gate               = new Gate
    val (carrier, mailbox) = (FakeCarrier(gate.pass()), FakeMailbox())
    val parcels            = Runtime(Parcels, newStore(), mailbox, carrier)
    useRuntimes(parcels) {
      send(parcels, "a")
      eventually(carrier.parcels, List("a"))
      send(parcels, "a")
      send(parcels, "b")
      eventually(parcels.read(Tracking("a")).sorted, List("Delayed", "Delayed", "Sent", "Sent"))
      eventually(parcels.read(Tracking("b")), List("Sent", "Delayed"))
      eventually(mailbox.parcels.sorted, List("a", "a", "a", "a", "b", "b"))
      eventually(carrier.parcels, List("a", "b"))
      gate.open()
      eventually(carrier.parcels, List("a", "b", "a"))
    }
  }

  // More than a runtime runs at once for one policy or one view.
  private val many = (1 to 40).map(n => s"parcel $n").toList

  test("policies run as many slow handlings at once as their parallelism, which don't delay the other work, and the others after them") {
    val (store, gate)      = (newStore(), new Gate)
    val (carrier, mailbox) = (FakeCarrier(gate.pass()), FakeMailbox())
    val older              = Runtime(RebuildSpec.NoView, store.node()).tap(_.close())
    val parcels            = Runtime(IsolationSpec.ParcelsAndPoints, store, mailbox, carrier)
    def send(id: String)   = parcels.send(Parcel(id, Parcel.Command.Send(puredomain.seconds(0))))
    def shipped            = carrier.parcels.partition(_.endsWith("by van")).toList.map(_.size)
    useRuntimes(parcels) {
      many.foreach(send)
      eventually(shipped, List(30, 16))
      send("late")
      eventually(("late" :: many).map(id => parcels.read(Tracking(id))).distinct, List(List("Sent", "Delayed")))
      eventually(mailbox.parcels.sorted, ("late" :: many).flatMap(id => List(id, id)).sorted)
      // Only the second pass of the rebuild finds this event.
      older.send(Points("ann", Points.Command.Earn(1))): Unit
      store.endHour()
      eventually(parcels.read(Earnings("ann")), 1)
      assertEquals(shipped, List(30, 16))
      gate.open()
      eventually(carrier.parcels.sorted, ("late" :: many).flatMap(id => List(id, s"$id by van")).sorted)
    }
  }

  test("a policy that reads two aggregates never handles more events at once than its parallelism, onFailure included, and handles them all") {
    val (store, gate)  = (newStore(), new Gate)
    val (ids, members) = ((1 to 10).map(n => s"parcel $n").toList, (1 to 10).map(n => s"member $n").toList)
    val carrier        = FakeCarrier(gate.pass())
    val sender         = Runtime(IsolationSpec.OneVan, store.node(), carrier).tap(_.close())
    ids.foreach(id => sender.send(Parcel(id, Parcel.Command.Send(puredomain.hours(1)))))
    members.foreach(member => sender.send(Points(member, Points.Command.Earn(1))): Unit)
    useRuntimes(Runtime(IsolationSpec.OneVan, store, carrier)) {
      eventually(carrier.parcels.size, 2)
      eventually(ids.map(id => sender.read(Tracking(id))).distinct, List(List("Sent")))
      gate.open()
      eventually(carrier.parcels.sorted, (ids ++ ids.map(id => s"$id again") ++ members).sorted)
      assertEquals(carrier.mostAtOnce.get, 2)
    }
  }

  test("more slow changes of a view than a runtime runs at once don't delay the other views and the deadlines") {
    val (store, gate) = (newStore(), new Gate)
    val faulty        = Runtime(Faulty, store.node()).tap(_.close())
    store.beforeGet = keys => if (keys.exists(_.group.startsWith("[\"value\",\"Fragile"))) gate.pass()
    useRuntimes(Runtime(Faulty, store)) {
      many.foreach { id =>
        faulty.send(Fault(id, Fault.Command.Divide(1))): Unit
        faulty.send(Fault(id, Fault.Command.ShareLater))
      }
      gate.waitUntilReached()
      eventually(many.map(id => faulty.read(Solid(id))).distinct, List(List(100, 100, 25)))
      assertEquals(many.map(id => faulty.read(Fragile(id))).distinct, List(Nil))
      gate.open()
      eventually(many.map(id => faulty.read(Fragile(id))).distinct, List(List(100, 100, 25)))
    }
  }

  test("a runtime starts the handlings of several events that wait each time that it looks for work") {
    val (store, carrier) = (newStore(), FakeCarrier(new Gate().pass()))
    val ids              = (1 to 5).map(n => s"parcel $n").toList
    val sender           = Runtime(Parcels, store.node(), FakeMailbox(), carrier).tap(_.close())
    ids.foreach(send(sender, _, puredomain.hours(1)))
    // The runtime can't look for work again while a handling runs.
    store.before = { case Call.Take if store.isHolding => throw new IOException("the store can't be reached") }
    useRuntimes(Runtime(Parcels, store, FakeMailbox(), carrier))(eventually(carrier.parcels.sorted, ids))
  }

  test("the events of one instance that wait for a policy follow each other without a pause") {
    val (store, carrier) = (newStore(), FakeCarrier())
    val sender           = Runtime(Parcels, store.node(), FakeMailbox(), carrier).tap(_.close())
    (1 to 30).foreach(_ => send(sender, "a", puredomain.hours(1)))
    // This would take longer than the test waits if the runtime paused after each parcel, as it does when it has
    // nothing to do.
    useRuntimes(Runtime(Parcels, store, FakeMailbox(), carrier))(eventually(carrier.parcels.size, 30, within = 2500.millis))
  }

  test("a handling and a view that take longer than their leases aren't run again, by their own runtime or by another one") {
    val (store, gate, view) = (newStore(), new Gate, new Gate)
    val carrier             = FakeCarrier(gate.pass())
    val slow                = store.node()
    slow.before = { case Call.Get => view.pass() }
    val sender              = Runtime(Parcels, store, FakeMailbox(), carrier).tap(_.close())
    (1 to 2).foreach(_ => send(sender, "a", puredomain.hours(1)))
    useRuntimes(Runtime.withLease(1.second)(Parcels, slow, FakeMailbox(), carrier)) {
      List(gate, view).foreach(_.waitUntilReached())
      val other = store.node()
      useRuntimes(Runtime.withLease(1.second)(Parcels, other, FakeMailbox(), carrier)) {
        // Each of the two has a renewal for each third of a lease, so they have taken longer than their leases by then.
        eventually(slow.calls { case Call.Renew => } >= 8, true)
        assertEquals((carrier.parcels, sender.read(Tracking("a"))), (List("a"), Nil))
        List(gate, view).foreach(_.open())
        eventually((carrier.parcels, sender.read(Tracking("a"))), (List("a", "a"), List("Sent", "Sent")))
      }
    }
  }

  test("a handling that is stopped and goes on all the same isn't run again by its own runtime, whose other work goes on") {
    val (store, stop, end) = (newStore(), new Gate, new Gate)
    val (node, look)       = (store.node(), new Gate)
    val carrier            = FakeCarrier {
      stop.passInterrupted()
      end.pass()
    }
    val mailbox            = FakeMailbox()
    val sender             = Runtime(Parcels, store, FakeMailbox(), carrier).tap(_.close())
    node.before = {
      case Call.Renew                                         => throw new IOException("the store can't be reached")
      // The runtime looks for work in the middle of the lease, and only gets the answer after it has stopped the handling.
      case Call.Take if node.calls { case Call.Renew => } > 0 => look.pass()
    }
    useRuntimes(Runtime.withLease(500.millis)(Parcels, node, mailbox, carrier)) {
      // Closing the runtime waits for the handling, so the gates open even if the test fails.
      try {
        send(sender, "a", puredomain.hours(1))
        end.waitUntilReached()
        look.waitUntilReached()
        node.endLeases()
        val claims = node.claims
        look.open()
        eventually(node.claims, claims + 1)
        send(sender, "b")
        eventually(sender.read(Tracking("b")), List("Sent", "Delayed"))
        eventually(mailbox.parcels.count(_ == "b"), 2)
        assertEquals(carrier.parcels, List("a"))
      } finally List(stop, end).foreach(_.open())
      eventually(carrier.parcels.sorted, List("a", "a", "b"))
    }
  }

  test("handlings that are stopped and go on all the same still count in the parallelism of a policy that reads two aggregates") {
    val (store, stop, end) = (newStore(), new Gate, new Gate(2))
    val node               = store.node()
    val carrier            = FakeCarrier {
      stop.passInterrupted()
      end.pass()
    }
    val sender             = Runtime(IsolationSpec.OneVan, store, carrier).tap(_.close())
    def send(id: String)   = sender.send(Parcel(id, Parcel.Command.Send(puredomain.hours(1))))
    node.before = { case Call.Renew => throw new IOException("the store can't be reached") }
    useRuntimes(Runtime.withLease(500.millis)(IsolationSpec.OneVan, node, carrier)) {
      try {
        List("a", "b").foreach(send)
        end.waitUntilReached()
        sender.send(Points("ann", Points.Command.Earn(1))): Unit
        // Wait twice so the runtime rechecks the limit before the gates open.
        List("c", "d").foreach { id =>
          send(id)
          eventually(sender.read(Tracking(id)), List("Sent"))
        }
        node.before = PartialFunction.empty
      } finally List(stop, end).foreach(_.open())
      eventually(carrier.parcels.contains("ann"), true)
      assertEquals(carrier.mostAtOnce.get, 2)
    }
  }

  test("a view that waits for a store that doesn't answer is stopped when its lease can't be renewed, and runs again later") {
    val store   = newStore()
    val sender  = Runtime(Parcels, store.node(), FakeMailbox(), FakeCarrier()).tap(_.close())
    val isFirst = new AtomicBoolean(true)
    store.before = {
      case Call.Renew                           => throw new IOException("the store can't be reached")
      case Call.Get if isFirst.getAndSet(false) => new Gate().pass()
    }
    send(sender, "a", puredomain.hours(1))
    useRuntimes(Runtime.withLease(500.millis)(Parcels, store, FakeMailbox(), FakeCarrier())) {
      eventually(sender.read(Tracking("a")), List("Sent"))
    }
  }

  test("a policy that closes its runtime doesn't wait for the other handlings, which may wait for it") {
    val (starts, ends)                      = (new CountDownLatch(2), new CountDownLatch(1))
    val lock                                = new Object
    lazy val parcels: Runtime[Parcels.type] = Runtime(Parcels, newStore(), FakeMailbox(), carrier)
    lazy val carrier                        = FakeCarrier {
      starts.countDown()
      lock.synchronized {
        starts.await()
        parcels.close()
        ends.countDown()
      }
    }
    List("a", "b").foreach(send(parcels, _))
    assert(ends.await(10, SECONDS))
    parcels.close()
  }

  test("two applications with different models on one store don't hold back each other") {
    val store   = newStore()
    val alarms  = Runtime(Alarms, store.node())
    val parcels = Runtime(Parcels, store.node(), FakeMailbox(), FakeCarrier(new Gate().pass()))
    val ids     = (1 to 20).map(n => s"alarm $n")
    useRuntimes(alarms, parcels) {
      ids.foreach { id =>
        send(parcels, id)
        alarms.send(Alarm(id, Alarm.Command.Set(early = false)), "ann")
      }
      eventually(ids.map(id => alarms.read(Rings(id))).distinct, List(List("ann")))
      eventually(ids.map(id => parcels.read(Tracking(id))).distinct, List(List("Sent", "Delayed")))
    }
    useRuntimes(Runtime(Alarms, store)) {
      ids.foreach(id => send(parcels, id))
      alarms.send(Alarm("last", Alarm.Command.Set(early = false)), "bob")
      eventually(alarms.read(Rings("last")), List("bob"))
    }
  }

  private val crash: PartialFunction[Call, Unit] = { case Call.Finish(_) => throw new IOException("crash") }

  for ((interruption, failure) <- List(("a crash", crash), ("an outage", WatchedStore.down)))
    test(s"$interruption only delays the task that it interrupts, and not the rest of its instance") {
      val (store, gate)      = (newStore(), new Gate)
      val (carrier, mailbox) = (FakeCarrier(gate.pass()), FakeMailbox())
      val parcels            = Runtime.withLease(longLease)(Parcels, store, mailbox, carrier)
      useRuntimes(parcels) {
        send(parcels, "a")
        eventually(parcels.read(Tracking("a")), List("Sent", "Delayed"))
        // Once the view and the other policy are done with both events, the next write that ends a turn is that of the
        // carrier.
        eventually(store.calls { case Call.Finish(2) => }, 2)
        eventually(store.isIdle, true)
        gate.waitUntilReached()
        val finishes = store.calls { case Call.Finish(_) => }
        store.before = failure
        gate.open()
        eventually(store.calls { case Call.Finish(_) => }, finishes + 1)
        eventually(store.isIdle, true)
        store.before = PartialFunction.empty
        send(parcels, "a")
        eventually(parcels.read(Tracking("a")), List("Sent", "Delayed", "Sent", "Delayed"))
        eventually(mailbox.parcels.size, 4)
        assertEquals(carrier.parcels.size, 1)
      }
    }
}

object IsolationSpec {
  val ParcelsAndPoints = Model(Parcel, Points)(Tracking, Shipping, Vans, Letters, Earnings)

  object Vans extends Policy(Carrier) {
    override val parallelism = 30
    val on                   = from(Parcel) { case (id, Parcel.Event.Sent) => Carrier.ship(s"$id by van") }
  }

  object Van extends Policy(Carrier) {
    override val retries     = Retries.none
    override val parallelism = 2
    val on                   = from(Parcel) {
      case (id, Parcel.Event.Sent) =>
        Carrier.ship(id)
        throw new IOException("the van broke down")
    }.orElse(from(Points) { case (member, _) => Carrier.ship(member) })
    override val onFailure   = from(Parcel) { case (id, _) => Carrier.ship(s"$id again") }
  }
  val OneVan = Model(Parcel, Points)(Tracking, Van)
}
