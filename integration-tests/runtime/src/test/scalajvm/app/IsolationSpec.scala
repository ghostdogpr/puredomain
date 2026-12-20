package app

import java.io.IOException
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch}
import java.util.concurrent.TimeUnit.SECONDS

import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

import fixtures.*

import crucible.{CallKey, Duration}
import crucible.runtime.*

/**
  * What is slow, fails or is interrupted only holds back itself, even with a single runtime.
  */
abstract class IsolationSpec extends RuntimeSuite {
  import WatchedStore.Call

  /**
    * Records each parcel that it ships, then runs `wait`.
    */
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

  private def send(parcels: Runtime[Parcels.type], id: String, deadline: Duration = crucible.seconds(0)): Unit =
    parcels.send(Parcel(id, Parcel.Command.Send(deadline)))

  test("a slow policy doesn't delay the views, the deadlines or the other policies, of its instance and of others") {
    val open               = new CountDownLatch(1)
    val (carrier, mailbox) = (FakeCarrier(open.await()), FakeMailbox())
    val parcels            = Runtime(Parcels, newStore(), mailbox, carrier)
    useRuntimes(parcels) {
      send(parcels, "a")
      eventually(carrier.parcels, List("a"))
      send(parcels, "a")
      send(parcels, "b", crucible.second(1))
      eventually(parcels.read(Tracking("a")).sorted, List("Delayed", "Delayed", "Sent", "Sent"))
      eventually(parcels.read(Tracking("b")), List("Sent", "Delayed"))
      eventually(mailbox.parcels.sorted, List("a", "a", "a", "a", "b", "b"))
      // The second event of the first instance waits for its first one.
      eventually(carrier.parcels, List("a", "b"))
      open.countDown()
      eventually(carrier.parcels, List("a", "b", "a"))
    }
  }

  test("as many slow handlings as a runtime runs at once don't delay the views and the deadlines, and the others run after them") {
    val open               = new CountDownLatch(1)
    val (carrier, mailbox) = (FakeCarrier(open.await()), FakeMailbox())
    val parcels            = Runtime(Parcels, newStore(), mailbox, carrier)
    val ids                = (1 to 40).map(n => s"parcel $n").toList
    useRuntimes(parcels) {
      ids.foreach(send(parcels, _))
      eventually(carrier.parcels.size, 16)
      send(parcels, "late")
      eventually(("late" :: ids).map(id => parcels.read(Tracking(id))).distinct, List(List("Sent", "Delayed")))
      assertEquals(carrier.parcels.size, 16)
      open.countDown()
      eventually(carrier.parcels.sorted, ("late" :: ids).sorted)
      eventually(mailbox.parcels.sorted, ("late" :: ids).flatMap(id => List(id, id)).sorted)
    }
  }

  test("the events of one instance that wait for a policy follow each other without a pause") {
    val (store, carrier) = (newStore(), FakeCarrier())
    val sender           = Runtime(Parcels, store.node(), FakeMailbox(), carrier)
    sender.close()
    (1 to 100).foreach(_ => send(sender, "a", crucible.hours(1)))
    // A pause of a runtime that has nothing to do after each of them would take longer than this waits.
    useRuntimes(Runtime(Parcels, store, FakeMailbox(), carrier))(eventually(carrier.parcels.size, 100))
  }

  test("a handling that takes longer than its lease isn't run again, by its own runtime or by another one") {
    val (store, open)      = (newStore(), new CountDownLatch(1))
    val (carrier, mailbox) = (FakeCarrier(open.await()), FakeMailbox())
    def openNode()         = Runtime.withLease(1.second)(Parcels, store.node(), mailbox, carrier)
    val parcels            = openNode()
    useRuntimes(parcels) {
      send(parcels, "a")
      eventually(carrier.parcels, List("a"))
      Thread.sleep(1500)
      assertEquals(carrier.parcels, List("a"))
      useRuntimes(openNode()) {
        Thread.sleep(1500)
        assertEquals(carrier.parcels, List("a"))
        open.countDown()
        // The next event is handled once the first one is complete.
        send(parcels, "a")
        eventually(carrier.parcels, List("a", "a"))
        eventually(mailbox.parcels.size, 4)
        assertEquals(carrier.parcels, List("a", "a"))
      }
    }
  }

  test("a fold that takes longer than its lease, and a handling that runs meanwhile, aren't done again by another runtime") {
    val (store, open) = (newStore(), new CountDownLatch(1))
    val (slow, other) = (store.node(), store.node())
    val carrier       = FakeCarrier(open.await())
    val model         = crucible.Model[Unit](Points, Referral, Card, Parcel)(Activity, Shipping)
    val sender        = Runtime(model, store, carrier)
    sender.close()
    useRuntimes(Runtime.withLease(1.second)(model, slow, carrier)) {
      sender.send(Parcel("a", Parcel.Command.Send(crucible.hours(1))))
      eventually(carrier.parcels, List("a"))
      slow.before = { case Call.Get => Thread.sleep(50) }
      val gets = slow.calls { case Call.Get => }
      Abort(sender.send(Referral("ann", Referral.Command.Refer((1 to 40).map(n => s"friend $n").toList)))): Unit
      eventually(slow.calls { case Call.Get => } > gets, true)
      useRuntimes(Runtime.withLease(1.second)(model, other, carrier)) {
        Thread.sleep(1800)
        assertEquals((carrier.parcels, other.calls { case Call.Get => }), (List("a"), 0))
        open.countDown()
      }
    }
  }

  test("a handling whose lease can't be renewed doesn't hold back the views and the deadlines, and isn't run again by its own runtime") {
    val (store, open) = (newStore(), new CountDownLatch(1))
    val node          = store.node()
    val carrier       = FakeCarrier(open.await())
    val sender        = Runtime(Parcels, store, FakeMailbox(), carrier)
    sender.close()
    useRuntimes(Runtime.withLease(300.millis)(Parcels, node, FakeMailbox(), carrier)) {
      send(sender, "a", crucible.hours(1))
      eventually(carrier.parcels, List("a"))
      node.before = { case Call.Renew => throw new IOException("the partition can't be reached") }
      Thread.sleep(500)
      send(sender, "b")
      eventually(sender.read(Tracking("b")), List("Sent", "Delayed"))
      assertEquals(carrier.parcels, List("a"))
      open.countDown()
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
    eventually(ends.getCount, 0L)
    parcels.close()
  }

  test("two applications with different models on one store don't hold back each other") {
    val (store, open) = (newStore(), new CountDownLatch(1))
    val alarms        = Runtime(Alarms, store.node())
    val parcels       = Runtime(Parcels, store.node(), FakeMailbox(), FakeCarrier(open.await()))
    val ids           = (1 to 20).map(n => s"alarm $n")
    useRuntimes(alarms, parcels) {
      ids.foreach { id =>
        send(parcels, id)
        alarms.send(Alarm(id, Alarm.Command.Set(early = false)), "ann")
      }
      eventually(ids.map(id => alarms.read(Rings(id))).distinct, List(List("ann")))
      eventually(ids.map(id => parcels.read(Tracking(id))).distinct, List(List("Sent", "Delayed")))
    }
    // What an application leaves when it stops doesn't hold back the other one either.
    useRuntimes(Runtime(Alarms, store)) {
      ids.foreach(id => send(parcels, id))
      alarms.send(Alarm("last", Alarm.Command.Set(early = false)), "bob")
      eventually(alarms.read(Rings("last")), List("bob"))
    }
  }

  // With the real lease, so the second runtime only takes the deadlines because the new one is due sooner than its end.
  test("a deadline that is scheduled while another one fires can be sent by a second runtime, and each is still sent once") {
    val shared       = newStore()
    val slow         = shared.node()
    val (late, open) = (new CountDownLatch(1), new CountDownLatch(1))
    val other        = Runtime(Alarms, shared.node())
    other.close()
    slow.before = {
      case Call.Get if late.getCount > 0 =>
        late.countDown()
        open.await()
    }
    other.send(Alarm("a", Alarm.Command.Set(early = false)), "ann")
    useRuntimes(Runtime(Alarms, slow)) {
      assert(late.await(5, SECONDS))
      other.send(Alarm("a", Alarm.Command.Set(early = false)), "bob")
      useRuntimes(Runtime(Alarms, shared)) {
        eventually(other.read(Rings("a")), List("ann", "bob"))
        open.countDown()
        val takes = slow.calls { case Call.Take => }
        eventually(slow.calls { case Call.Take => } >= takes + 3, true)
        assertEquals(other.read(Rings("a")), List("ann", "bob"))
      }
    }
  }

  // Waits until a runtime has nothing to do, when it only looks for tasks.
  private def waitUntilIdle(store: WatchedStore): Unit = {
    def others      = store.calls { case call if call != Call.Take => }
    def takes       = store.calls { case Call.Take => }
    val (made, now) = (others, takes)
    eventually(takes >= now + 3, true)
    if (others != made) waitUntilIdle(store)
  }

  private val crash: PartialFunction[Call, Unit] = { case Call.Finish(_) => throw new IOException("crash") }

  // With the real lease, which is longer than a test waits, so the rest of the instance can't wait for it.
  for ((interruption, failure) <- List(("a crash", crash), ("an outage", WatchedStore.down)))
    test(s"$interruption only delays the task that it interrupts, and not the rest of its instance") {
      val (store, open)      = (newStore(), new CountDownLatch(1))
      val (carrier, mailbox) = (FakeCarrier(open.await()), FakeMailbox())
      val parcels            = Runtime(Parcels, store, mailbox, carrier)
      useRuntimes(parcels) {
        send(parcels, "a")
        eventually(parcels.read(Tracking("a")), List("Sent", "Delayed"))
        eventually((carrier.parcels.size, mailbox.parcels.size), (1, 2))
        waitUntilIdle(store)
        // The write that ends the handling of the carrier fails.
        val finishes = store.calls { case Call.Finish(_) => }
        store.before = failure
        open.countDown()
        eventually(store.calls { case Call.Finish(_) => }, finishes + 1)
        eventually(store.isIdle, true)
        store.before = PartialFunction.empty
        send(parcels, "a")
        eventually(parcels.read(Tracking("a")), List("Sent", "Delayed", "Sent", "Delayed"))
        eventually(mailbox.parcels.size, 4)
        // This handling, and those after it, wait for the lease.
        assertEquals(carrier.parcels.size, 1)
      }
    }
}
