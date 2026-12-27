package app

import java.io.IOException
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch}
import java.util.concurrent.TimeUnit.SECONDS

import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

import puredomain.{CallKey, Duration}
import puredomain.runtime.*

abstract class IsolationSpec extends RuntimeSuite {
  import WatchedStore.Call

  // Records each parcel that it ships, then runs `wait`.
  final private class FakeCarrier(wait: => Unit = ()) extends Carrier {
    private val calls = new ConcurrentLinkedQueue[String]

    def ship(parcel: String)(using CallKey): Unit = {
      calls.add(parcel): Unit
      wait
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
      // The second shipment of "a" waits for the first one.
      eventually(carrier.parcels, List("a", "b"))
      gate.open()
      eventually(carrier.parcels, List("a", "b", "a"))
    }
  }

  test("as many slow handlings as a runtime runs at once don't delay the views and the deadlines, and the others run after them") {
    val gate               = new Gate
    val (carrier, mailbox) = (FakeCarrier(gate.pass()), FakeMailbox())
    val parcels            = Runtime(Parcels, newStore(), mailbox, carrier)
    val ids                = (1 to 17).map(n => s"parcel $n").toList
    useRuntimes(parcels) {
      ids.foreach(send(parcels, _))
      eventually(carrier.parcels.size, 16)
      send(parcels, "late")
      eventually(("late" :: ids).map(id => parcels.read(Tracking(id))).distinct, List(List("Sent", "Delayed")))
      assertEquals(carrier.parcels.size, 16)
      gate.open()
      eventually(carrier.parcels.sorted, ("late" :: ids).sorted)
      eventually(mailbox.parcels.sorted, ("late" :: ids).flatMap(id => List(id, id)).sorted)
    }
  }

  test("a runtime starts the handlings of several events that wait each time that it looks for work") {
    val (store, carrier) = (newStore(), FakeCarrier(new Gate().pass()))
    val ids              = (1 to 5).map(n => s"parcel $n").toList
    val sender           = Runtime(Parcels, store.node(), FakeMailbox(), carrier)
    sender.close()
    ids.foreach(send(sender, _, puredomain.hours(1)))
    // The runtime can't look for work again while a handling runs.
    store.before = { case Call.Take if store.isHolding => new Gate().pass() }
    useRuntimes(Runtime(Parcels, store, FakeMailbox(), carrier))(eventually(carrier.parcels.sorted, ids))
  }

  test("the events of one instance that wait for a policy follow each other without a pause") {
    val (store, carrier) = (newStore(), FakeCarrier())
    val sender           = Runtime(Parcels, store.node(), FakeMailbox(), carrier)
    sender.close()
    (1 to 100).foreach(_ => send(sender, "a", puredomain.hours(1)))
    // This would take longer than the test waits if the runtime paused after each parcel, as it does when it has
    // nothing to do.
    useRuntimes(Runtime(Parcels, store, FakeMailbox(), carrier))(eventually(carrier.parcels.size, 100, within = 5.seconds))
  }

  test("a handling and a view that take longer than their leases aren't run again, by their own runtime or by another one") {
    val (store, gate, view) = (newStore(), new Gate, new Gate)
    val carrier             = FakeCarrier(gate.pass())
    val slow                = store.node()
    // The view of the first runtime waits here, on the thread of its steps.
    slow.before = { case Call.Get => view.pass() }
    val sender              = Runtime(Parcels, store, FakeMailbox(), carrier)
    sender.close()
    (1 to 2).foreach(_ => send(sender, "a", puredomain.hours(1)))
    useRuntimes(Runtime.withLease(1.second)(Parcels, slow, FakeMailbox(), carrier)) {
      List(gate, view).foreach(_.waitUntilReached())
      val other = store.node()
      useRuntimes(Runtime.withLease(1.second)(Parcels, other, FakeMailbox(), carrier)) {
        // Each of the two has a renewal for each third of a lease, so they have taken longer than their leases by then.
        eventually(slow.calls { case Call.Renew => } >= 8, true)
        assertEquals((carrier.parcels, sender.read(Tracking("a"))), (List("a"), Nil))
        List(gate, view).foreach(_.open())
        // The next event is handled once the first one is complete.
        eventually((carrier.parcels, sender.read(Tracking("a"))), (List("a", "a"), List("Sent", "Sent")))
      }
    }
  }

  test("a handling that is stopped and goes on all the same isn't run again by its own runtime, whose views and deadlines go on") {
    val (store, stop, end) = (newStore(), new Gate, new Gate)
    val (node, look)       = (store.node(), new Gate)
    val carrier            = FakeCarrier {
      stop.passInterrupted()
      end.pass()
    }
    val sender             = Runtime(Parcels, store, FakeMailbox(), carrier)
    sender.close()
    node.before = {
      case Call.Renew                                         => throw new IOException("the store can't be reached")
      // The runtime looks for work in the middle of the lease, and only gets the answer after it has stopped the handling.
      case Call.Take if node.calls { case Call.Renew => } > 0 => look.pass()
    }
    useRuntimes(Runtime.withLease(500.millis)(Parcels, node, FakeMailbox(), carrier)) {
      // Closing the runtime waits for the handling, so the gates open even if the test fails.
      try {
        send(sender, "a", puredomain.hours(1))
        end.waitUntilReached()
        look.waitUntilReached()
        node.endLeases()
        val takes = node.calls { case Call.Take => }
        look.open()
        eventually(node.calls { case Call.Take => } > takes, true)
        send(sender, "b")
        eventually(sender.read(Tracking("b")), List("Sent", "Delayed"))
        assertEquals(carrier.parcels, List("a"))
      } finally List(stop, end).foreach(_.open())
      eventually(carrier.parcels.sorted, List("a", "a", "b"))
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
    // The work that a stopped application leaves doesn't hold back the other one either.
    useRuntimes(Runtime(Alarms, store)) {
      ids.foreach(id => send(parcels, id))
      alarms.send(Alarm("last", Alarm.Command.Set(early = false)), "bob")
      eventually(alarms.read(Rings("last")), List("bob"))
    }
  }

  // The second runtime only takes the deadlines in time because the new one is due before the end of the lease.
  test("a deadline that is scheduled while another one fires can be sent by a second runtime, and each is still sent once") {
    val shared       = newStore()
    val (slow, gate) = (shared.node(), new Gate)
    val other        = Runtime(Alarms, shared.node())
    other.close()
    slow.before = { case Call.Get => gate.pass() }
    other.send(Alarm("a", Alarm.Command.Set(early = false)), "ann")
    useRuntimes(Runtime.withLease(longLease)(Alarms, slow)) {
      gate.waitUntilReached()
      other.send(Alarm("a", Alarm.Command.Set(early = false)), "bob")
      useRuntimes(Runtime(Alarms, shared)) {
        eventually(other.read(Rings("a")), List("ann", "bob"))
        val takes = slow.calls { case Call.Take => }
        gate.open()
        // The late runtime is done with the deadline once it looks for other work.
        eventually(slow.calls { case Call.Take => } > takes, true)
        other.send(Alarm("b", Alarm.Command.Set(early = false)), "cy")
        eventually(other.read(Rings("b")), List("cy"))
        assertEquals(other.read(Rings("a")), List("ann", "bob"))
      }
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
        // This handling and the next ones of the same policy wait for the lease.
        assertEquals(carrier.parcels.size, 1)
      }
    }
}
