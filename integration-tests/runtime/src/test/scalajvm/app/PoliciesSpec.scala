package app

import java.io.IOException
import java.util.concurrent.{CopyOnWriteArrayList, CountDownLatch}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import scala.concurrent.duration.DurationInt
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
    val calls                                   = new CopyOnWriteArrayList[(to: String, amount: Int, key: String, at: Long)]
    @volatile var before: (String, Int) => Unit = (_, _) => ()

    def transfer(to: String, amount: Int)(using call: CallKey): String = {
      calls.add((to, amount, call.key, System.currentTimeMillis())): Unit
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
    val refunding                   = Runtime.withLease(100.millis)(Refunding, store, transfers, notices)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(10)))
      eventually(notices.told.size, 2)
      assert(crashed.get)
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

  test("closing a runtime interrupts the policies that run, and returns once they have ended") {
    val (transfers, notices) = (FakeTransfers(), FakeNotices())
    val ends                 = new AtomicInteger
    transfers.before = (_, _) =>
      try Thread.sleep(60000)
      finally {
        Thread.sleep(100)
        ends.incrementAndGet(): Unit
      }
    val refunding            = Runtime(Refunding, newStore(), transfers, notices)
    useRuntimes(refunding) {
      List("ann", "bob", "cy").foreach(member => refunding.send(Refund(member, Ask(10))))
      eventually(transfers.calls.size, 3)
    }
    assertEquals(ends.get, 3)
  }

  test("closing a runtime returns once its policies have ended, even when the thread that closes it is interrupted") {
    val (transfers, notices) = (FakeTransfers(), FakeNotices())
    val (open, ended)        = (new CountDownLatch(1), new AtomicBoolean(false))
    transfers.before = (_, _) =>
      try Thread.sleep(60000)
      catch {
        case _: InterruptedException =>
          open.await()
          ended.set(true)
      }
    val refunding            = Runtime(Refunding, newStore(), transfers, notices)
    refunding.send(Refund("ann", Ask(10)))
    eventually(transfers.calls.size, 1)
    val seen                 = new CopyOnWriteArrayList[(Boolean, Boolean)]
    val closing              = Thread.ofVirtual().start { () =>
      refunding.close()
      seen.add((ended.get, Thread.currentThread().isInterrupted)): Unit
    }
    eventually(closing.getState, Thread.State.WAITING)
    closing.interrupt()
    Thread.sleep(100)
    open.countDown()
    closing.join()
    assertEquals(seen.asScala.toList, List((true, true)))
  }

  test("a runtime that is late to read a job leaves the next one of its instance to the runtime that has them") {
    val (shared, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val (slow, gate)                 = (shared.node(), new Gate)
    slow.before = { case Call.Read | Call.Renew => gate.pass() }
    transfers.before = (_, amount) => if (amount == 20) throw new IOException("the bank is down")
    val late                         = Runtime.withLease(100.millis)(Refunding, slow, transfers, notices)
    useRuntimes(late) {
      List(10, 20).foreach(amount => late.send(Refund("ann", Ask(amount))))
      gate.waitUntilReached()
      useRuntimes(Runtime(Refunding, shared, transfers, notices)) {
        // It waits to try the second job again when the late one reads it.
        eventually(transfers.payments, List(("ann", 10), ("ann", 20)))
        gate.open.countDown()
        eventually(transfers.payments.size, 3)
        val tries = transfers.calls.asScala.filter(_.amount == 20).map(_.at).toList
        assert(tries.zip(tries.drop(1)).forall((a, b) => b - a >= 1000), tries)
      }
    }
  }

  test("closing a runtime stops a policy before its next call, even if the store swallowed the interruption") {
    val (store, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val settling                    = new CountDownLatch(1)
    store.before = {
      case Call.Write if !transfers.calls.isEmpty =>
        settling.countDown()
        try Thread.sleep(60000)
        catch { case _: InterruptedException => () }
    }
    notices.before = () => Thread.sleep(60000)
    val refunding                   = Runtime(Refunding, store, transfers, notices)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(10)))
      settling.await()
    }
    assertEquals(notices.told.size, 0)
  }

  test("a policy whose send failed calls nothing after it, even if it catches the failure, since it runs again from the start") {
    val (store, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val failed                      = new AtomicBoolean(false)
    store.before = { case Call.Write if !transfers.calls.isEmpty && failed.compareAndSet(false, true) => throw new IOException("down") }
    val refunding                   = Runtime.withLease(100.millis)(Careful.Refunding, store, transfers, notices)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(10)))
      eventually(refunding.query(Refund.transfers("ann")), List("t-ann-10"))
      assertEquals((failed.get, notices.told.size), (true, 0))
    }
  }

  test("a policy sends a command without a context to an aggregate that reads none, in a model that has one") {
    val (transfers, notices) = (FakeTransfers(), FakeNotices())
    val signed               = Runtime(Signed, newStore(), transfers, notices)
    useRuntimes(signed) {
      Abort(signed.send(Refund("ann", Ask(10)), "ann", id = "1")): Unit
      eventually(notices.told.size, 1)
      assertEquals(signed.query(Refund.transfers("ann"), "bob"), List("t-ann-10"))
      // The aggregate reads no context, so another caller who sends the same command with the id gets the first reply.
      Abort(signed.send(Refund("ann", Ask(10)), "bob", id = "1")): Unit
      // The events of an instance are handled in order, so a second refund of 10 would come before this one.
      signed.send(Refund("ann", Ask(20)), "ann")
      eventually(notices.told.size, 2)
      assertEquals(transfers.payments, List(("ann", 10), ("ann", 20)))
    }
  }

  test("a rerun that sends another command where the first run sent one dead-letters its job at once, even if it catches the failure") {
    val shared                      = newStore()
    val (first, transfers, notices) = (shared.node(), FakeTransfers(), FakeNotices())
    val crashed                     = new AtomicBoolean(false)
    notices.before = () => if (notices.told.size == 1) first.crashBeforeNextFinish(crashed)
    val before                      = Runtime.withLease(500.millis)(Refunding, first, transfers, notices)
    before.send(Refund("ann", Ask(10)))
    eventually(crashed.get, true)
    before.close()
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
    val before                       = Runtime(Refunding, first, transfers, notices)
    before.send(Refund("ann", Ask(10)))
    // The job waits for its retry once the write that keeps its first failure is done.
    eventually(first.calls { case Call.Finish(_) => }, 1)
    eventually(first.isIdle, true)
    before.close()
    val after                        = Runtime(Refunding, shared.node(), transfers, notices)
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
    val before                       = Runtime(Refunding, shared, transfers, notices)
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
    val refunding            = Runtime(Refunding, newStore(), transfers, notices)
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
    transfers.before = (_, _) => throw new IOException("the bank is down")
    val refunding                   = Runtime(Refunding, store, transfers, notices)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(30)))
      eventually(refunding.deadLetters.map(_.event), List("Asked(30)"))
      val (letters, dropped) = (refunding.deadLetters, new AtomicBoolean(false))
      // The retries of the second job replace it, so the next job that is removed is this one, by the write that keeps its letter.
      store.before = { case Call.Finish(1) if dropped.compareAndSet(false, true) => letters.foreach(refunding.drop(_): Unit) }
      refunding.send(Refund("ann", Ask(10)))
      eventually(refunding.deadLetters.map(l => (l.event, l.attempts)), List(("Asked(10)", 3)))
      Thread.sleep(500)
      assertEquals((dropped.get, transfers.calls.asScala.count(_.amount == 10)), (true, 3))
      assertEquals(refunding.deadLetters.map(_.event), List("Asked(10)"))
    }
  }

  test("the only dead letter of an instance that is replayed twice at the same time is replayed once") {
    val (store, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    transfers.before = (_, _) => throw new IOException("the bank is down")
    val refunding                   = Runtime(Refunding, store, transfers, notices)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(10)))
      eventually(refunding.deadLetters.size, 1)
      transfers.before = (_, _) => ()
      val (letters, replayed) = (refunding.deadLetters, new AtomicBoolean(false))
      // The other replay is done between what the first one reads and what it writes.
      store.before = { case Call.Write if replayed.compareAndSet(false, true) => assertEquals(letters.map(refunding.replay), List(true)) }
      assertEquals(letters.map(refunding.replay), List(false))
      eventually(refunding.query(Refund.transfers("ann")), List("t-ann-10"))
      Thread.sleep(500)
      assertEquals((replayed.get, transfers.calls.size), (true, 4))
    }
  }

  test("a runtime fails at startup, naming each problem, when it isn't given a capability that a policy needs, or a policy's retries are invalid") {
    assertEquals(
      intercept[IllegalArgumentException](Runtime(Refunding, newStore())).getMessage,
      "Refunds needs a Transfers. Give the runtime one.\nRefunds needs a Notices. Give the runtime one."
    )
    assertEquals(
      intercept[IllegalArgumentException](Runtime(Refunding, newStore(), FakeNotices())).getMessage,
      "Refunds needs a Transfers. Give the runtime one."
    )
    assertEquals(
      intercept[IllegalArgumentException](Runtime(Hastily, newStore())).getMessage,
      "Hasty's retries are invalid: attempts is 0, and must be at least 1, max is shorter than first."
    )
  }

  test("a failing capability is retried, then becomes a dead letter that doesn't block the events after it, and can be replayed") {
    val (transfers, notices) = (FakeTransfers(), FakeNotices())
    // A message that was cut in the middle of a character.
    transfers.before = (_, amount) => if (amount == 10) throw new IOException(s"the bank refused $amount \ud83d")
    val refunding            = Runtime(Refunding, newStore(), transfers, notices)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(10)))
      refunding.send(Refund("ann", Ask(20)))
      refunding.send(Refund("bob", Ask(5)))
      // Another instance doesn't wait for the retries.
      eventually(refunding.query(Refund.transfers("bob")), List("t-bob-5"))
      assert(transfers.payments.count(_ == ("ann", 10)) < 3)

      eventually(refunding.query(Refund.transfers("ann")), List("t-ann-20"))
      // The events of an instance are handled in order: the next one waits until the first one is dead.
      assertEquals(transfers.payments.filter(_._1 == "ann"), List(("ann", 10), ("ann", 10), ("ann", 10), ("ann", 20)))
      // The wait doubles after each failure. A busy runtime may try later, but never sooner.
      val tries  = transfers.calls.asScala.filter(_.amount == 10).map(_.at).toList
      assert(tries.zip(tries.drop(1)).map((a, b) => b - a).zip(List(1000L, 2000L)).forall(_ >= _), tries)
      val letter = refunding.deadLetters match {
        case List(one) => one
        case other     => fail(s"one dead letter was expected: $other")
      }
      assertEquals(
        (letter.policy, letter.aggregate, letter.instance, letter.event, letter.error, letter.attempts),
        ("Refunds", "Refund", "ann", "Asked(10)", "java.io.IOException: the bank refused 10 ?", 3)
      )

      transfers.before = (_, _) => ()
      assert(refunding.replay(letter))
      eventually(refunding.query(Refund.transfers("ann")), List("t-ann-20", "t-ann-10"))
      assertEquals(transfers.calls.asScala.filter(_.amount == 10).map(_.key).distinct.size, 1)
      assertEquals(refunding.deadLetters, Nil)
      assert(!refunding.replay(letter))
      assert(!refunding.drop(letter))
    }
  }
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
  val Refunding = crucible.Model[Unit](Refund)(Refunds)
}

/**
  * A newer version of `Refunds`, which doesn't read the events of `Refund` any more.
  */
object Moved {
  object Refunds extends crucible.Policy[Unit] {
    val on = from(Points) { case _ => () }
  }
  val Refunding = crucible.Model[Unit](Refund, Points)(Refunds)
}
