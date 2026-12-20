package app

import java.io.IOException
import java.time.Duration
import java.util.concurrent.{CopyOnWriteArrayList, CountDownLatch}
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import scala.jdk.CollectionConverters.*

import fixtures.*
import fixtures.Refund.Command.Ask

import crucible.CallKey
import crucible.runtime.*

abstract class PoliciesSpec extends RuntimeSuite {
  import WatchedStore.Call

  /**
    * Records each call with its key, and runs `before` in it, which can throw or make the runtime crash.
    */
  final private class FakeTransfers extends Transfers {
    val calls                                   = new CopyOnWriteArrayList[(to: String, amount: Int, key: String)]
    @volatile var before: (String, Int) => Unit = (_, _) => ()

    def transfer(to: String, amount: Int)(using call: CallKey): String = {
      calls.add((to, amount, call.key)): Unit
      before(to, amount)
      s"t-$to-$amount"
    }

    def payments: List[(String, Int)] = calls.asScala.map(c => (c.to, c.amount)).toList
  }

  final private class FakeNotices extends Notices {
    val told                         = new CopyOnWriteArrayList[(to: String, text: String, key: String)]
    @volatile var before: () => Unit = () => ()

    def tell(to: String, text: String)(using call: CallKey): Unit = {
      told.add((to, text, call.key)): Unit
      before()
    }
  }

  test("a job rerun after a crash makes its calls again with the same keys, and its sends are applied once") {
    val (store, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val crashed                     = new AtomicBoolean(false)
    // The write after the first notice is the one that finishes the job.
    notices.before = () => if (notices.told.size == 1) store.crashBeforeNextFinish(crashed)
    val refunding                   = Runtime(Refunding, store, transfers, notices)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(10)))
      eventually(crashed.get, true)
      store.endLeases()
      eventually(notices.told.size, 2)
      assertEquals(transfers.payments, List(("ann", 10), ("ann", 10)))
      val (transferred, told) = (transfers.calls.asScala.map(_.key).toList, notices.told.asScala.map(_.key).toList)
      assertEquals((transferred.distinct.size, told.distinct.size), (1, 1))
      assertNotEquals(transferred, told)
      assertEquals(refunding.query(Refund.transfers("ann")), List("t-ann-10"))
    }
  }

  test("a capability that keeps its thread's interruption doesn't stop the commands that the policy sends after it") {
    val (transfers, notices) = (FakeTransfers(), FakeNotices())
    transfers.before = (_, _) => Thread.currentThread().interrupt()
    val refunding            = Runtime(Refunding, newStore(), transfers, notices)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(10)))
      eventually(notices.told.size, 1)
      assertEquals(refunding.query(Refund.transfers("ann")), List("t-ann-10"))
    }
  }

  test("closing a runtime interrupts the policies that run, and returns once they have ended, even when the thread that closes it is interrupted") {
    val (transfers, notices) = (FakeTransfers(), FakeNotices())
    val (starts, stops)      = (new CountDownLatch(3), new CountDownLatch(3))
    val (gate, ends)         = (new Gate, new AtomicInteger)
    transfers.before = (_, _) => {
      starts.countDown()
      try new Gate().pass()
      finally {
        stops.countDown()
        gate.pass()
        ends.incrementAndGet(): Unit
      }
    }
    val refunding            = Runtime(Refunding, newStore(), transfers, notices)
    useRuntimes(refunding) {
      List("ann", "bob", "cy").foreach(member => refunding.send(Refund(member, Ask(10))))
      assert(starts.await(10, SECONDS))
      val seen    = new CopyOnWriteArrayList[(ends: Int, isInterrupted: Boolean)]
      val closing = Thread.ofVirtual().start { () =>
        refunding.close()
        seen.add((ends.get, Thread.currentThread().isInterrupted)): Unit
      }
      assert(stops.await(10, SECONDS))
      closing.interrupt()
      assert(!closing.join(Duration.ofMillis(50)))
      gate.open()
      assert(closing.join(Duration.ofSeconds(10)))
      assertEquals(seen.asScala.toList, List((3, true)))
    }
  }

  test("a runtime that is late to read a job leaves the next one of its instance to the runtime that has them") {
    val (shared, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val (slow, gate, steps)          = (shared.node(), new Gate, new Gate)
    val isDown                       = new AtomicBoolean(true)
    slow.before = {
      case Call.Read                   => gate.pass()
      // So that it doesn't take the job again itself.
      case Call.Take if slow.isHolding => steps.pass()
    }
    transfers.before = (_, amount) => if (amount == 20 && isDown.getAndSet(false)) throw new IOException("the bank is down")
    val late                         = Runtime(Hourly.Refunding, slow, transfers, notices)
    useRuntimes(late) {
      List(10, 20).foreach(amount => late.send(Refund("ann", Ask(amount))))
      gate.waitUntilReached()
      slow.endLeases()
      useRuntimes(Runtime(Hourly.Refunding, shared, transfers, notices)) {
        // It waits to try the second job again when the late one reads it.
        eventually(shared.calls { case Call.Finish(0) => }, 1)
        eventually(shared.isIdle, true)
        gate.open()
        steps.open()
        eventually(slow.isIdle, true)
        shared.endHour()
        eventually(transfers.payments, List(("ann", 10), ("ann", 20), ("ann", 20)))
        late.send(Refund("ann", Ask(30)))
        eventually(transfers.payments, List(("ann", 10), ("ann", 20), ("ann", 20), ("ann", 30)))
      }
    }
  }

  test("closing a runtime stops a policy before its next call, even if the store swallowed the interruption") {
    val (store, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val gate                        = new Gate
    store.before = { case Call.Write if !transfers.calls.isEmpty => gate.passInterrupted() }
    val refunding                   = Runtime(Refunding, store, transfers, notices)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(10)))
      gate.waitUntilReached()
    }
    assertEquals(notices.told.size, 0)
  }

  test("a policy whose send failed calls nothing after it, even if it catches the failure, since it runs again from the start") {
    val (store, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val failed                      = new AtomicBoolean(false)
    store.before = { case Call.Write if !transfers.calls.isEmpty && failed.compareAndSet(false, true) => throw new IOException("down") }
    val refunding                   = Runtime(Careful.Refunding, store, transfers, notices)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(10)))
      eventually(failed.get, true)
      store.endLeases()
      eventually(refunding.query(Refund.transfers("ann")), List("t-ann-10"))
      assertEquals(notices.told.size, 0)
    }
  }

  test("a rerun that sends another command where the first run sent one dead-letters its job at once, even if it catches the failure") {
    val shared                      = newStore()
    val (first, transfers, notices) = (shared.node(), FakeTransfers(), FakeNotices())
    val crashed                     = new AtomicBoolean(false)
    notices.before = () => if (notices.told.size == 1) first.crashBeforeNextFinish(crashed)
    val before                      = Runtime(Refunding, first, transfers, notices)
    useRuntimes(before) {
      before.send(Refund("ann", Ask(10)))
      eventually(crashed.get, true)
    }
    first.endLeases()
    // A newer version of the policy, which pays twice as much and so settles the refund with another transfer.
    val after                       = Runtime(Doubled.Refunding, shared.node(), transfers, notices)
    useRuntimes(after) {
      eventually(after.deadLetters.map(l => (l.policy, l.instance, l.attempts)), List(("Refunds", "ann", 1)))
      val error = "java.lang.IllegalStateException: An earlier run sent another command, or another context, to Refund ann in the same place"
      assert(after.deadLetters.forall(_.error.startsWith(error)))
      assertEquals(transfers.payments, List(("ann", 10), ("ann", 20)))
      assertEquals(notices.told.size, 1)
      assertEquals(after.query(Refund.transfers("ann")), List("t-ann-10"))
    }
  }

  test("a job's failures are counted across restarts, and a replay gives it a new budget of retries") {
    val (shared, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    transfers.before = (_, _) => throw new IOException("the bank is down")
    val first                        = shared.node()
    val before                       = Runtime(Hourly.Refunding, first, transfers, notices)
    useRuntimes(before) {
      before.send(Refund("ann", Ask(10)))
      // The job waits for its retry once the write that keeps its first failure is done.
      eventually(first.calls { case Call.Finish(_) => }, 1)
      eventually(first.isIdle, true)
    }
    first.endHour()
    val after                        = Runtime(Quick.Refunding, shared.node(), transfers, notices)
    useRuntimes(after) {
      eventually(after.deadLetters.map(_.attempts), List(3))
      assertEquals(transfers.calls.size, 3)
      assertEquals(after.deadLetters.map(after.replay), List(true))
      eventually(after.deadLetters.map(_.attempts), List(3))
      assertEquals(transfers.calls.size, 6)
      assertEquals(transfers.calls.asScala.map(_.key).distinct.size, 1)
    }
  }

  test("a dead letter whose aggregate its policy doesn't read any more isn't replayed, and stays") {
    val (shared, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    transfers.before = (_, _) => throw new IOException("the bank is down")
    val before                       = Runtime(Quick.Refunding, shared, transfers, notices)
    val after                        = Runtime(Moved.Refunding, shared.node())
    useRuntimes(before, after) {
      before.send(Refund("ann", Ask(10)))
      eventually(after.deadLetters.map(_.aggregate), List("Refund"))
      assertEquals(after.deadLetters.map(after.replay), List(false))
      assertEquals(after.deadLetters.map(after.drop), List(true))
    }
  }

  test("dead letters of several instances are listed together, and replaying or dropping one leaves the others") {
    val (transfers, notices) = (FakeTransfers(), FakeNotices())
    transfers.before = (_, _) => throw new IOException("the bank is down")
    val refunding            = Runtime(Quick.Refunding, newStore(), transfers, notices)
    def instances            = refunding.deadLetters.map(_.instance).toSet
    useRuntimes(refunding) {
      val members = List("ann", "bob", "cy")
      members.foreach(member => refunding.send(Refund(member, Ask(10))))
      eventually(instances, members.toSet)
      transfers.before = (_, _) => ()
      val letters = refunding.deadLetters.map(letter => letter.instance -> letter).toMap
      assertEquals(letters.get("ann").map(refunding.replay), Some(true))
      assertEquals(letters.get("bob").map(refunding.drop), Some(true))
      assertEquals(instances, Set("cy"))
      eventually(refunding.query(Refund.transfers("ann")), List("t-ann-10"))
      assertEquals(List("ann", "bob").flatMap(letters.get).map(refunding.replay), List(false, false))
      assertEquals(refunding.query(Refund.transfers("bob")), Nil)
      assertEquals(refunding.deadLetters, letters.get("cy").toList)
    }
  }

  test("a dead letter dropped while another of its instance is kept doesn't make the job of the other run again") {
    val (store, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    transfers.before = (_, amount) => if (amount != 20) throw new IOException("the bank is down")
    val refunding                   = Runtime(Quick.Refunding, store, transfers, notices)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(30)))
      eventually(refunding.deadLetters.map(_.event), List("Asked(30)"))
      val (letters, dropped) = (refunding.deadLetters, new AtomicBoolean(false))
      // The second job is removed by the write that keeps its letter.
      store.before = { case Call.Finish(2) if dropped.compareAndSet(false, true) => letters.foreach(refunding.drop(_): Unit) }
      refunding.send(Refund("ann", Ask(10)))
      eventually(refunding.deadLetters.map(l => (l.event, l.attempts)), List(("Asked(10)", 3)))
      // This one comes after the others.
      refunding.send(Refund("ann", Ask(20)))
      eventually(refunding.query(Refund.transfers("ann")), List("t-ann-20"))
      assertEquals((dropped.get, transfers.calls.asScala.count(_.amount == 10)), (true, 3))
      assertEquals(refunding.deadLetters.map(_.event), List("Asked(10)"))
    }
  }

  test("the only dead letter of an instance that is replayed twice at the same time is replayed once") {
    val (store, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    transfers.before = (_, _) => throw new IOException("the bank is down")
    val refunding                   = Runtime(Quick.Refunding, store, transfers, notices)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(10)))
      eventually(refunding.deadLetters.size, 1)
      transfers.before = (_, _) => ()
      val (letters, replayed) = (refunding.deadLetters, new AtomicBoolean(false))
      // The other replay is done between what the first one reads and what it writes.
      store.before = { case Call.Write if replayed.compareAndSet(false, true) => assertEquals(letters.map(refunding.replay), List(true)) }
      assertEquals(letters.map(refunding.replay), List(false))
      // This one comes after what the replays left.
      refunding.send(Refund("ann", Ask(20)))
      eventually(refunding.query(Refund.transfers("ann")), List("t-ann-10", "t-ann-20"))
      assertEquals((replayed.get, transfers.calls.size), (true, 5))
    }
  }

  test("a failing capability is retried, then becomes a dead letter that doesn't block the events after it, even if its message can't be encoded") {
    val (transfers, notices) = (FakeTransfers(), FakeNotices())
    // A message that was cut in the middle of a character.
    transfers.before = (_, amount) => if (amount == 10) throw new IOException(s"the bank refused $amount \ud83d")
    val refunding            = Runtime(Quick.Refunding, newStore(), transfers, notices)
    useRuntimes(refunding) {
      List(10, 20).foreach(amount => refunding.send(Refund("ann", Ask(amount))))
      eventually(refunding.query(Refund.transfers("ann")), List("t-ann-20"))
      assertEquals(transfers.payments, List(("ann", 10), ("ann", 10), ("ann", 10), ("ann", 20)))
      assertEquals(refunding.deadLetters.map(l => (l.event, l.error)), List(("Asked(10)", "java.io.IOException: the bank refused 10 ?")))
    }
  }
}

/**
  * A version of `Refunds` that tries three times without waiting.
  */
object Quick {
  object Refunds extends crucible.Policy[(Transfers, Notices)] {
    override val retries = crucible.Retries(attempts = 3, first = crucible.seconds(0), max = crucible.seconds(0))
    val on               = fixtures.Refunds.on
  }
  val Refunding = crucible.Model(Refund)(Refunds)
}

/**
  * A version of `Refunds` that waits for an hour before it tries again, which a test ends with `WatchedStore.endHour`.
  */
object Hourly {
  object Refunds extends crucible.Policy[(Transfers, Notices)] {
    override val retries = crucible.Retries(attempts = 3, first = crucible.hour(1), max = crucible.hour(1))
    val on               = fixtures.Refunds.on
  }
  val Refunding = crucible.Model(Refund)(Refunds)
}

/**
  * A version of `Refunds` that tells the customer when it can't settle the refund.
  */
object Careful {
  object Refunds extends crucible.Policy[(Transfers, Notices)] {
    val on = from(Refund) {
      case (refund, Refund.Event.Asked(amount)) =>
        val transfer = Transfers.transfer(refund, amount)
        try send(Refund(refund, Refund.Command.Settle(transfer)))
        catch { case _: Exception => Notices.tell(refund, "not refunded") }
    }
  }
  val Refunding = crucible.Model(Refund)(Refunds)
}

/**
  * A newer version of `Refunds`, which pays twice as much and catches what fails, as a deploy can change it while it pays a refund.
  */
object Doubled {
  object Refunds extends crucible.Policy[(Transfers, Notices)] {
    val on = from(Refund) {
      case (refund, Refund.Event.Asked(amount)) =>
        val transfer = Transfers.transfer(refund, amount * 2)
        try {
          send(Refund(refund, Refund.Command.Settle(transfer)))
          Notices.tell(refund, s"refunded ${amount * 2}")
        } catch { case _: Exception => () }
    }
  }
  val Refunding = crucible.Model(Refund)(Refunds)
}

/**
  * A newer version of `Refunds`, which doesn't read the events of `Refund` any more.
  */
object Moved {
  object Refunds extends crucible.Policy[Unit] {
    val on = from(Points) { case _ => () }
  }
  val Refunding = crucible.Model(Refund, Points)(Refunds)
}
