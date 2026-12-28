package app

import java.io.IOException
import java.time.Duration
import java.util.concurrent.{CopyOnWriteArrayList, CountDownLatch}
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}

import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*
import scala.util.chaining.*

import fixtures.*
import fixtures.Refund.Command.Ask

import puredomain.CallKey
import puredomain.runtime.*

abstract class PoliciesSpec extends RuntimeSuite {
  import WatchedStore.Call

  // Records each call with its key, and runs `before`, which can throw or make the runtime crash.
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

  private def crash[R <: Runtime[?]](node: WatchedStore, runtime: => R)(start: R => Unit = (_: R) => ()): Unit = {
    val finish = new Gate
    node.before = {
      // A poll that reaches the store after endLeases could reclaim the job for the closed runtime.
      case Call.Take if node.isHolding => throw new IOException("crash")
      case Call.Finish(_)              => finish.pass()
      // A runtime that crashes gives nothing back.
      case Call.Renew                  => throw new IOException("crash")
    }
    val opened = runtime
    useRuntimes(opened) {
      start(opened)
      finish.waitUntilReached()
    }
    node.endLeases()
  }

  test("a job rerun after a crash makes its calls again with the same keys, and each of its sends is applied once, even if two are equal") {
    val (store, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val crashed                     = new AtomicBoolean(false)
    // The write after the first notice is the one that completes the job.
    notices.before = () => if (notices.told.size == 1) store.crashBeforeNextFinish(crashed)
    val refunding                   = Runtime(Repeating.Refunding, store, transfers, notices)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(10)))
      eventually(crashed.get, true)
      store.endLeases()
      eventually(notices.told.size, 2)
      assertEquals(transfers.payments, List(("ann", 10), ("ann", 10)))
      val (transferred, told) = (transfers.calls.asScala.map(_.key).toList, notices.told.asScala.map(_.key).toList)
      assertEquals((transferred.distinct.size, told), (1, transferred))
      assertEquals(refunding.query(Refund.transfers("ann")), List("t-ann-10", "t-ann-10", "closed"))
    }
  }

  test("the outcomes of the commands of a policy are kept while it tries again, and removed by the write that completes its job") {
    val (store, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val kept                        = new CopyOnWriteArrayList[Int]
    notices.before = () => {
      kept.add(store.outcomes): Unit
      if (notices.told.size < 3) throw new IOException("no mail")
    }
    val refunding                   = Runtime(Quick.Refunding, store, transfers, notices)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(10)))
      eventually((notices.told.size, store.outcomes), (3, 0))
      assertEquals(kept.asScala.toList, List(1, 1, 1))
      assertEquals(refunding.query(Refund.transfers("ann")), List("t-ann-10"))
      // The command of the test, then a send for each attempt, two retries, the start of the last attempt and its end.
      assertEquals(store.keysOfWrites.size, 8)
    }
  }

  test("the outcomes of the commands of a policy are kept while it tries again, even if its runtime keeps those of the application for no time") {
    val (store, transfers, notices, gate) = (newStore(), FakeTransfers(), FakeNotices(), new Gate)
    notices.before = () =>
      if (!gate.isReached) {
        gate.pass()
        throw new IOException("no mail")
      }
    def open(node: WatchedStore)          = Runtime(Rewarding.Refunding, node, Settings(keepOutcomes = 0.seconds), transfers, notices)
    val (rewarding, node)                 = (open(store), store.node())
    useRuntimes(rewarding) {
      rewarding.send(Refund("ann", Ask(10)))
      gate.waitUntilReached()
      // Another runtime looks for old outcomes when it starts.
      useRuntimes(open(node))(eventually(node.calls { case Call.Sweep => } == 1 && node.isIdle, true))
      gate.open()
      eventually(rewarding.query(Refund.transfers("ann")), List("t-ann-10"))
      assertEquals((notices.told.size, rewarding.send(Points("ann", Points.Command.Earn(0)))), (2, 1))
    }
  }

  test("a policy that tries once doesn't look for outcomes that an earlier attempt could have saved") {
    val (store, transfers) = (newStore(), FakeTransfers())
    val paying             = Runtime(PayingOnce, store, transfers, FakeNotices())
    useRuntimes(paying) {
      paying.send(Refund("ann", Ask(10)))
      eventually((paying.query(Refund.transfers("ann")), store.outcomes, paying.lag(Payouts)), (List("t-ann-10"), 0, 0.seconds))
      assertEquals(store.calls { case Call.List => }, 0)
    }
  }

  test("the outcomes of a policy that matches no case on its last attempt are removed") {
    val (shared, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val first                        = shared.node()
    crash(first, Runtime(Refunding, first, transfers, notices))(_.send(Refund("ann", Ask(5))))
    assertEquals(first.outcomes, 1)
    useRuntimes(Runtime(Unsure.Refunding, shared.node(), transfers))(eventually(first.outcomes, 0))
  }

  test("the outcomes of the commands of a dead letter are kept until its replay completes") {
    val (store, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    notices.before = () => throw new IOException("no mail")
    val refunding                   = Runtime(Repeating.Refunding, store, transfers, notices)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(10)))
      eventually(refunding.deadLetters.size, 1)
      assertEquals(store.outcomes, 3)
      notices.before = () => ()
      assertEquals(refunding.deadLetters.map(refunding.replay), List(true))
      eventually((notices.told.size, store.outcomes), (4, 0))
      assertEquals(refunding.query(Refund.transfers("ann")), List("t-ann-10", "t-ann-10", "closed"))
    }
  }

  for (call <- List("transfer", "notice"))
    test(s"a policy that waits for its $call while its instance is deleted neither completes nor sends, and handles the next event") {
      val (store, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
      val gate                        = new Gate
      if (call == "transfer") transfers.before = (_, _) => gate.pass() else notices.before = () => gate.pass()
      val refunding                   = Runtime(Refunding, store, transfers, notices)
      val other                       = Runtime(Refunding, store.node(), transfers, notices).tap(_.close())
      useRuntimes(refunding) {
        refunding.send(Refund("ann", Ask(10)))
        gate.waitUntilReached()
        other.delete(Refund, "ann")
        assertEquals(refunding.query(Refund.transfers("ann")), Nil)
        other.send(Refund("ann", Ask(20)))
        gate.open()
        eventually((refunding.query(Refund.transfers("ann")), notices.told.asScala.lastOption.map(_.text)), (List("t-ann-20"), Some("refunded 20")))
        eventually(store.outcomes, 0)
        assertEquals((transfers.payments, refunding.deadLetters), (List(("ann", 10), ("ann", 20)), Nil))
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

  test(
    "closing a runtime interrupts the policies that run, and returns once they have ended and another runtime can run them, even when the thread that closes it is interrupted"
  ) {
    val (store, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val (starts, stops)             = (new CountDownLatch(3), new CountDownLatch(3))
    val (gate, ends)                = (new Gate, new AtomicInteger)
    transfers.before = (_, _) => {
      starts.countDown()
      try new Gate().pass()
      finally {
        stops.countDown()
        gate.pass()
        ends.incrementAndGet(): Unit
      }
    }
    val refunding                   = Runtime.withLease(longLease)(Refunding, store, transfers, notices)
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
    transfers.before = (_, _) => ()
    useRuntimes(Runtime(Refunding, store.node(), transfers, notices)) {
      eventually(notices.told.asScala.map(_.to).toList.sorted, List("ann", "bob", "cy"))
    }
  }

  test("closing a runtime whose store is down tries only once to give back its work") {
    val (store, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    transfers.before = (_, _) => new Gate().pass()
    val refunding                   = Runtime.withLease(longLease)(Refunding, store, transfers, notices)
    useRuntimes(refunding) {
      List("ann", "bob", "cy").foreach(member => refunding.send(Refund(member, Ask(10))))
      eventually(transfers.calls.size, 3)
      store.before = WatchedStore.down
    }
    assertEquals(store.calls { case Call.Renew => }, 1)
  }

  test("a runtime that is late to read a job leaves the next one of its instance to the runtime that has them") {
    val (shared, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val (slow, gate, steps)          = (shared.node(), new Gate, new Gate)
    val isDown                       = new AtomicBoolean(true)
    slow.before = {
      case Call.Read                   => gate.pass()
      // Keeps the late runtime from taking the job again itself.
      case Call.Take if slow.isHolding => steps.pass()
    }
    transfers.before = (_, amount) => if (amount == 20 && isDown.getAndSet(false)) throw new IOException("the bank is down")
    val late                         = Runtime(Hourly.Refunding, slow, transfers, notices)
    useRuntimes(late) {
      List(10, 20).foreach(amount => late.send(Refund("ann", Ask(amount))))
      gate.waitUntilReached()
      slow.endLeases()
      useRuntimes(Runtime(Hourly.Refunding, shared, transfers, notices)) {
        // The second job waits for its retry when the late runtime reads it.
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

  test("a policy whose send is interrupted while it waits for its turn runs again from the start, even if it catches the interruption") {
    val (store, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val (gate, handling)            = (new Gate, new AtomicReference[Thread])
    val refunding                   = Runtime(Careful.Refunding, store, transfers, notices)
    transfers.before = (_, _) =>
      if (transfers.calls.size == 1) {
        store.before = { case Call.Write if !gate.isReached => gate.pass() }
        start(refunding.send(Refund("ann", Ask(20)))): Unit
        gate.waitUntilReached()
        handling.set(Thread.currentThread())
      }
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(10)))
      eventually(Option(handling.get).nonEmpty, true)
      waitUntilParked(handling.get)
      handling.get.interrupt()
      assert(handling.get.join(Duration.ofSeconds(10)))
      gate.open()
      store.endLeases()
      eventually(refunding.query(Refund.transfers("ann")), List("t-ann-10", "t-ann-20"))
      assertEquals(notices.told.size, 0)
    }
  }

  test("a rerun of a newer version, with commands to others before the first one and the calls in another order, keeps their keys") {
    val (shared, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val (first, second)              = (shared.node(), shared.node())
    crash(first, Runtime(Refunding, first, transfers, notices))(_.send(Refund("ann", Ask(10))))
    val after                        = Runtime(Rewarding.Refunding, second, transfers, notices)
    useRuntimes(after) {
      eventually((transfers.calls.size, second.isHolding), (2, false))
      val keys = transfers.calls.asScala.map(_.key).toList
      assertEquals((keys.distinct.size, notices.told.asScala.map(_.key).toList), (1, keys))
      assertEquals((after.query(Refund.transfers("ann")), after.deadLetters), (List("t-ann-10"), Nil))
      assertEquals(after.query(Refund.transfers("bob")), List("closed"))
    }
  }

  test("a rerun that sends another command in the place of the first one dead-letters its job at once, even if it catches the failure") {
    val shared                      = newStore()
    val (first, transfers, notices) = (shared.node(), FakeTransfers(), FakeNotices())
    crash(first, Runtime(Refunding, first, transfers, notices))(_.send(Refund("ann", Ask(10))))
    // The newer version pays twice as much, so it tries to settle the refund with another transfer.
    val after                       = Runtime(Doubled.Refunding, shared.node(), transfers, notices)
    useRuntimes(after) {
      eventually(after.deadLetters.map(l => (l.policy, l.instance, l.attempts)), List(("Refunds", "ann", 1)))
      val error =
        "java.lang.IllegalStateException: Command 1 from Refunds.on to Refund ann, or its context, isn't the same as on an earlier attempt. " +
          "A policy must send the same commands in the same order each time that it handles an event."
      assertEquals(after.deadLetters.map(_.error), List(error))
      assertEquals(transfers.payments, List(("ann", 10), ("ann", 20)))
      assertEquals(notices.told.size, 1)
      assertEquals(after.query(Refund.transfers("ann")), List("t-ann-10"))
    }
  }

  // Runs `Payback` until its transaction is saved, then gives the bank more money.
  private def payThenCrash(shared: WatchedStore, notices: Notices, amount: Int): Unit = {
    val (first, other) = (shared.node(), Runtime(Banking, shared.node()))
    def deposit()      = Abort(other.send(Account(Payback.bank, Account.Command.Deposit(10)))): Unit
    useRuntimes(other) {
      deposit()
      crash(first, Runtime(Paying, first, notices))(_.send(Refund("ann", Ask(amount))))
      deposit()
    }
  }

  for ((amount, told, balance) <- List((4, "the bank has 6 left", 16), (11, "the bank only has 10", 20)))
    test(s"a transaction of a policy is applied once and has the same outcome after a crash: $told") {
      val (shared, notices) = (newStore(), FakeNotices())
      payThenCrash(shared, notices, amount)
      val (second, bank)    = (shared.node(), Runtime(Banking, shared.node()))
      useRuntimes(Runtime(Paying, second, notices), bank) {
        eventually((notices.told.size, second.isHolding), (2, false))
        assertEquals(notices.told.asScala.map(_.text).toList, List(told, told))
        assertEquals(bank.send(Total(List(Payback.bank))), balance)
      }
    }

  test("a newer version of a policy that sends another transaction in the place of the first one gives up at once") {
    val (shared, notices) = (newStore(), FakeNotices())
    payThenCrash(shared, notices, amount = 4)
    val (after, bank)     = (Runtime(Generous.Paying, shared.node(), notices), Runtime(Banking, shared.node()))
    useRuntimes(after, bank) {
      eventually(after.deadLetters.map(_.attempts), List(1))
      assert(after.deadLetters.forall(_.error.contains("Command 1 from Payback.on to Transfer, or its context,")), after.deadLetters)
      assertEquals(bank.send(Total(List(Payback.bank))), 16)
    }
  }

  test("the onFailure of a policy whose send is refused handles the event, and only onFailure runs again after a crash") {
    val (shared, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val (first, second)              = (shared.node(), shared.node())
    crash(first, Runtime(Refunding, first, transfers, notices))(_.send(Refund("ann", Ask(10))))
    crash(second, Runtime(Recovering.Refunding, second, transfers, notices))()
    val after                        = Runtime(Recovering.Refunding, shared.node(), transfers, notices)
    useRuntimes(after) {
      eventually(notices.told.size, 3)
      assertEquals(notices.told.asScala.map(_.text).toList, List("refunded 10", "10 may be late", "10 may be late"))
      assertEquals(notices.told.asScala.map(_.key).distinct.size, 2)
      assertEquals(transfers.payments, List(("ann", 10), ("ann", 20)))
      assertEquals(after.deadLetters, Nil)
    }
  }

  for ((amount, told, errors) <- List((10, List("10 may be late"), Nil), (5, Nil, List("The last attempt was interrupted."))))
    test(s"a crash during the last attempt doesn't make its call again, and leaves the event to onFailure or to a dead letter: a refund of $amount") {
      val (store, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
      val crashed                     = new AtomicBoolean(false)
      store.before = { case Call.Write if !transfers.calls.isEmpty && crashed.compareAndSet(false, true) => throw new IOException("crash") }
      val refunding                   = Runtime(PayingOnce, store, transfers, notices)
      useRuntimes(refunding) {
        refunding.send(Refund("ann", Ask(amount)))
        eventually(crashed.get, true)
        store.endLeases()
        eventually(
          (transfers.payments, notices.told.asScala.map(_.text).toList, refunding.deadLetters.map(_.error)),
          (List(("ann", amount)), told, errors)
        )
        assertEquals(refunding.query(Refund.transfers("ann")), Nil)
      }
    }

  test("a runtime that is closed during the last attempt leaves the event to the onFailure of another one") {
    val (shared, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val (first, gate)                = (shared.node(), new Gate)
    transfers.before = (_, _) => gate.pass()
    val before                       = Runtime.withLease(longLease)(PayingOnce, first, transfers, notices)
    useRuntimes(before) {
      before.send(Refund("ann", Ask(10)))
      gate.waitUntilReached()
    }
    assertEquals(notices.told.size, 0)
    useRuntimes(Runtime(PayingOnce, shared.node(), transfers, notices)) {
      eventually(notices.told.size, 1)
      assertEquals(transfers.payments, List(("ann", 10)))
    }
  }

  test("a last attempt that takes longer than its lease keeps it") {
    val (shared, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val (stores, gate)               = (List.fill(2)(shared.node()), new Gate)
    transfers.before = (_, _) => gate.pass()
    val nodes                        = stores.map(Runtime.withLease(1.second)(PayingOnce, _, transfers, notices))
    useRuntimes(nodes*) {
      nodes.foreach(_.send(Refund("ann", Ask(10))))
      gate.waitUntilReached()
      // There is a renewal for each third of a lease, so the attempt has taken longer than its lease by then.
      eventually(stores.map(_.calls { case Call.Renew => }).sum >= 5, true)
      gate.open()
      eventually(nodes.map(_.query(Refund.transfers("ann"))).distinct, List(List("t-ann-10", "t-ann-10")))
      assertEquals((transfers.calls.size, notices.told.size), (2, 0))
    }
  }

  for ((what, isStuck) <- List(("fails", false), ("doesn't answer", true)))
    test(
      s"a handling is stopped before another runtime runs it when the store $what, and calls and sends nothing more even if it catches the interruption"
    ) {
      val (shared, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
      val (first, gate, answer)        = (shared.node(), new Gate, new Gate)
      val (steps, isRunning)           = (new CopyOnWriteArrayList[String], new AtomicBoolean(false))
      transfers.before = (_, _) => {
        steps.add(if (isRunning.getAndSet(true)) "started too soon" else "started"): Unit
        gate.passInterrupted()
        isRunning.set(false)
      }
      // The first runtime could still save what it does.
      first.before = { case Call.Renew | Call.Take if first.isHolding => if (isStuck) answer.pass() else throw new IOException("connection refused") }
      val sender                       = Runtime(Careful.Refunding, shared, transfers, notices).tap(_.close())
      sender.send(Refund("ann", Ask(10)))
      useRuntimes(Runtime.withLease(3.seconds)(Careful.Refunding, first, transfers, notices)) {
        gate.waitUntilReached()
        val second = shared.node()
        // Closing the first runtime waits for the store, so it answers even if the test fails.
        try
          useRuntimes(Runtime(Careful.Refunding, second, transfers, notices)) {
            eventually(steps.size, 2)
            assertEquals(first.calls { case Call.Write | Call.Finish(_) => }, 0)
            assertEquals((steps.asScala.toList, sender.query(Refund.transfers("ann"))), (List("started", "started"), Nil))
            gate.open()
            eventually(sender.query(Refund.transfers("ann")), List("t-ann-10"))
            assertEquals(notices.told.size, 0)
          }
        finally answer.open()
      }
    }

  test("a last attempt whose lease can't be renewed is stopped, and leaves the event to onFailure") {
    val (store, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    transfers.before = (_, _) => new Gate().pass()
    store.before = { case Call.Renew => throw new IOException("connection refused") }
    val refunding                   = Runtime.withLease(2.seconds)(PayingOnce, store, transfers, notices)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(10)))
      eventually(notices.told.size, 1)
      assertEquals(transfers.payments, List(("ann", 10)))
    }
  }

  test("a policy that gives up on an event has a new lease for its last attempt, even if the renewals of the first one failed") {
    val (shared, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val (first, second)              = (shared.node(), shared.node())
    val (gate, steps)                = (new Gate, new Gate)
    val ended                        = new AtomicBoolean(false)
    first.before = {
      case Call.Write if first.isHolding && ended.compareAndSet(false, true) => first.endLeases()
      // Keeps the first runtime from taking the job again itself.
      case Call.Take if first.isHolding                                      => steps.pass()
    }
    transfers.before = (_, _) => gate.pass()
    val runtime                      = Runtime(PayingOnce, first, transfers, notices)
    useRuntimes(runtime) {
      runtime.send(Refund("ann", Ask(10)))
      gate.waitUntilReached()
      useRuntimes(Runtime(PayingOnce, second, transfers, notices)) {
        eventually(second.calls { case Call.Take => } >= 2, true)
        gate.open()
        steps.open()
        runtime.send(Refund("ann", Ask(20)))
        eventually(runtime.query(Refund.transfers("ann")), List("t-ann-10", "t-ann-20"))
        assertEquals((transfers.payments, notices.told.size), (List(("ann", 10), ("ann", 20)), 0))
      }
    }
  }

  test("a last attempt whose task another runtime has taken sends nothing after the onFailure of this runtime") {
    val (shared, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val (late, gate, steps)          = (shared.node(), new Gate, new Gate)
    transfers.before = (_, amount) => if (amount == 10) gate.pass()
    // Keeps the late runtime from taking the job again itself.
    late.before = { case Call.Take if late.isHolding => steps.pass() }
    val before                       = Runtime(PayingOnce, late, transfers, notices)
    useRuntimes(before) {
      before.send(Refund("ann", Ask(10)))
      gate.waitUntilReached()
      late.endLeases()
      useRuntimes(Runtime(PayingOnce, shared.node(), transfers, notices)) {
        eventually(notices.told.size, 1)
        // What the late runtime does right after its send, whether the store refuses it or not.
        def next = late.calls { case Call.Get | Call.Finish(_) => }
        val done = next
        gate.open()
        eventually(next > done, true)
        steps.open()
        before.send(Refund("ann", Ask(20)))
        eventually(before.query(Refund.transfers("ann")), List("t-ann-20"))
        assertEquals(transfers.payments, List(("ann", 10), ("ann", 20)))
      }
    }
  }

  test("a policy doesn't give up on an event that no case of on matches, even after a crash") {
    val (store, transfers) = (newStore(), FakeTransfers())
    val crashed            = new AtomicBoolean(false)
    store.crashBeforeNextFinish(crashed)
    // An older version of the policy, which handles this event.
    val before             = Runtime(Refunding, store.node(), transfers, FakeNotices()).tap(_.close())
    before.send(Refund("ann", Ask(5)))
    val refunding          = Runtime(Unsure.Refunding, store, transfers)
    useRuntimes(refunding) {
      eventually(crashed.get, true)
      store.endLeases()
      refunding.send(Refund("ann", Ask(10)))
      eventually(refunding.query(Refund.transfers("ann")), List("t-ann-10"))
      assertEquals(refunding.deadLetters, Nil)
    }
  }

  test("an event that no case of on matches gives no work to a policy") {
    val (store, transfers) = (newStore(), FakeTransfers())
    val refunding          = Runtime(Unsure.Refunding, store, transfers)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(5)))
      assertEquals(store.keysOfWrites.flatten.filter(_.group.contains("Refunds")), Nil)
      refunding.send(Refund("ann", Ask(10)))
      eventually(refunding.query(Refund.transfers("ann")), List("t-ann-10"))
    }
  }

  test("a guard that calls a capability doesn't call it on the thread of the command") {
    val (transfers, threads) = (FakeTransfers(), new CopyOnWriteArrayList[Thread])
    transfers.before = (_, _) => threads.add(Thread.currentThread()): Unit
    val refunding            = Runtime(Guarded.Refunding, newStore(), transfers)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(10)))
      eventually(refunding.query(Refund.transfers("ann")), List("10"))
      assertEquals((threads.size, threads.contains(Thread.currentThread())), (1, false))
    }
  }

  test("each send of onFailure is applied once, and its event is a dead letter at once when a rerun sends another command in the place of one") {
    val (shared, transfers) = (newStore(), FakeTransfers())
    val (first, second)     = (shared.node(), shared.node())
    crash(first, Runtime(Unsure.Refunding, first, transfers))(_.send(Refund("ann", Ask(10))))
    crash(second, Runtime(Unsure.Refunding, second, transfers))()
    val after               = Runtime(Sorry.Refunding, shared.node(), transfers)
    useRuntimes(after) {
      eventually(after.deadLetters.map(_.attempts), List(1))
      assert(after.deadLetters.forall(_.error.contains("Command 2 from Refunds.onFailure to Refund ann,")))
      assertEquals(after.query(Refund.transfers("ann")), List("t-ann-10", "unknown", "unknown"))
      assertEquals(transfers.payments, List(("ann", 10)))
    }
  }

  test("a runtime that is late to start the last attempt doesn't make its call when another one has taken the job") {
    val (shared, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    val (slow, gate, steps)          = (shared.node(), new Gate, new Gate)
    slow.before = {
      case Call.Write                  => gate.pass()
      // Keeps the late runtime from taking the job again itself.
      case Call.Take if slow.isHolding => steps.pass()
    }
    val sender                       = Runtime(PayingOnce, shared, transfers, notices).tap(_.close())
    useRuntimes(Runtime(PayingOnce, slow, transfers, notices)) {
      sender.send(Refund("ann", Ask(10)))
      gate.waitUntilReached()
      slow.endLeases()
      val other = shared.node()
      useRuntimes(Runtime(PayingOnce, other, transfers, notices)) {
        eventually((sender.query(Refund.transfers("ann")), other.isHolding), (List("t-ann-10"), false))
      }
      gate.open()
      steps.open()
      sender.send(Refund("ann", Ask(20)))
      eventually(sender.query(Refund.transfers("ann")), List("t-ann-10", "t-ann-20"))
      assertEquals(transfers.payments, List(("ann", 10), ("ann", 20)))
    }
  }

  test("a job's failures are counted across restarts, and a replay gives it a new budget of retries") {
    val (shared, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    transfers.before = (_, _) => throw new IOException("the bank is down")
    val first                        = shared.node()
    val before                       = Runtime(Hourly.Refunding, first, transfers, notices)
    useRuntimes(before) {
      before.send(Refund("ann", Ask(10)))
      // The job waits for its retry once its first failure is saved.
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

  test(
    "a dead letter whose aggregate its policy doesn't read any more isn't replayed, and stays with the outcomes of its commands until it is dropped or its instance deleted"
  ) {
    val (shared, transfers, notices) = (newStore(), FakeTransfers(), FakeNotices())
    notices.before = () => throw new IOException("no mail")
    val before                       = Runtime(Quick.Refunding, shared, transfers, notices)
    useRuntimes(before) {
      List("ann", "bob").foreach(refund => before.send(Refund(refund, Ask(10))))
      eventually(before.deadLetters.size, 2)
      val node  = shared.node()
      val after = Runtime(Moved.Refunding, node)
      useRuntimes(after) {
        eventually(node.calls { case Call.Take => } > 1, true)
        assertEquals(after.deadLetters.map(after.replay), List(false, false))
        assertEquals((after.deadLetters.map(_.aggregate), shared.outcomes), (List("Refund", "Refund"), 2))
        after.delete(Refund, "ann")
        assertEquals((after.deadLetters.map(_.instance), shared.outcomes), (List("bob"), 1))
        assertEquals(after.deadLetters.map(after.drop), List(true))
        assertEquals(shared.outcomes, 0)
      }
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
      // The write that adds the letter of the second job also removes the job.
      store.before = { case Call.Finish(2) if dropped.compareAndSet(false, true) => letters.foreach(refunding.drop(_): Unit) }
      refunding.send(Refund("ann", Ask(10)))
      eventually(refunding.deadLetters.map(l => (l.event, l.attempts)), List(("Asked(10)", 3)))
      // This refund is handled after the others.
      refunding.send(Refund("ann", Ask(20)))
      eventually(refunding.query(Refund.transfers("ann")), List("t-ann-20"))
      assertEquals((dropped.get, transfers.calls.asScala.count(_.amount == 10)), (true, 3))
      assertEquals(refunding.deadLetters.map(_.event), List("Asked(10)"))
    }
  }

  test("a dead letter replayed while another event of its instance is retried comes after this one, and before the later events") {
    val (transfers, notices, gate) = (FakeTransfers(), FakeNotices(), new Gate)
    transfers.before = (_, _) => throw new IOException("the bank is down")
    val refunding                  = Runtime(Quick.Refunding, newStore(), transfers, notices)
    useRuntimes(refunding) {
      refunding.send(Refund("ann", Ask(10)))
      eventually(refunding.deadLetters.size, 1)
      transfers.before = (_, amount) =>
        if (amount == 20 && !gate.isReached) {
          gate.pass()
          throw new IOException("the bank is down")
        }
      refunding.send(Refund("ann", Ask(20)))
      gate.waitUntilReached()
      assertEquals(refunding.deadLetters.map(refunding.replay), List(true))
      refunding.send(Refund("ann", Ask(30)))
      gate.open()
      eventually(refunding.query(Refund.transfers("ann")), List("t-ann-20", "t-ann-10", "t-ann-30"))
      assertEquals(transfers.payments.map(_._2), List(10, 10, 10, 20, 20, 10, 30))
    }
  }

  for ((moment, sent) <- List(("before", 0), ("after", 1)))
    test(s"an instance that is deleted just $moment a policy sends a command for its event leaves no outcome, and the policy sends nothing more") {
      val (shared, transfers, notices, gate) = (newStore(), FakeTransfers(), FakeNotices(), new Gate)
      val (node, sender)                     = (shared.node(), Runtime(Rewarding.Refunding, shared, transfers, notices).tap(_.close()))
      if (sent == 0) node.before = { case Call.Write => gate.pass() } else notices.before = () => gate.pass()
      useRuntimes(Runtime.withLease(longLease)(Rewarding.Refunding, node, transfers, notices)) {
        sender.send(Refund("ann", Ask(10)))
        gate.waitUntilReached()
        sender.delete(Refund, "ann")
        gate.open()
        // It handles this event once it is done with the other one.
        sender.send(Refund("ann", Ask(20)))
        eventually(sender.query(Refund.transfers("ann")), List("t-ann-20"))
        eventually(node.outcomes, 0)
        assertEquals(sender.send(Points("ann", Points.Command.Earn(0))), sent + 1)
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
      // The other replay happens between the read and the write of this one.
      store.before = { case Call.Write if replayed.compareAndSet(false, true) => assertEquals(letters.map(refunding.replay), List(true)) }
      assertEquals(letters.map(refunding.replay), List(false))
      // This refund is handled after what the replays left.
      refunding.send(Refund("ann", Ask(20)))
      eventually(refunding.query(Refund.transfers("ann")), List("t-ann-10", "t-ann-20"))
      assertEquals((replayed.get, transfers.calls.size), (true, 5))
    }
  }

  test("a failing capability is retried, then becomes a dead letter that doesn't block the events after it, even if its message can't be encoded") {
    val (transfers, notices) = (FakeTransfers(), FakeNotices())
    // A message that is cut in the middle of a character.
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

object Quick {
  object Refunds extends puredomain.Policy(Transfers, Notices, Refund) {
    override val retries = puredomain.Retries(attempts = 3, first = puredomain.seconds(0), max = puredomain.seconds(0))
    val on               = fixtures.Refunds.on
  }
  val Refunding = puredomain.Model(Refund)(Refunds)
}

// A version of `Quick.Refunds` that settles each refund twice, then closes it.
object Repeating {
  object Refunds extends puredomain.Policy(Transfers, Notices, Refund) {
    override val retries = Quick.Refunds.retries
    val on               = from(Refund) {
      case (refund, Refund.Event.Asked(amount)) =>
        val settle = Refund.Command.Settle(Transfers.transfer(refund, amount))
        send(Refund(refund, settle))
        send(Refund(refund, settle))
        send(Refund(refund, Refund.Command.Settle("closed")))
        Notices.tell(refund, s"refunded $amount")
    }
  }
  val Refunding = puredomain.Model(Refund)(Refunds)
}

// A version of `Refunds` that waits an hour before it tries again. A test ends this wait with `WatchedStore.endHour`.
object Hourly {
  object Refunds extends puredomain.Policy(Transfers, Notices, Refund) {
    override val retries = puredomain.Retries(attempts = 3, first = puredomain.hour(1), max = puredomain.hour(1))
    val on               = fixtures.Refunds.on
  }
  val Refunding = puredomain.Model(Refund)(Refunds)
}

// A version of `Refunds` that tries to tell the customer when it can't settle the refund.
object Careful {
  object Refunds extends puredomain.Policy(Transfers, Notices, Refund) {
    val on = from(Refund) {
      case (refund, Refund.Event.Asked(amount)) =>
        val (notice, transfer) = (key("notice"), Transfers.transfer(refund, amount))
        try send(Refund(refund, Refund.Command.Settle(transfer)))
        catch { case _: Exception => Notices.tell(refund, "not refunded")(using notice) }
    }
  }
  val Refunding = puredomain.Model(Refund)(Refunds)
}

// A newer version of `Refunds`, which pays twice as much and catches what fails.
object Doubled {
  object Refunds extends puredomain.Policy(Transfers, Notices, Refund) {
    val on = from(Refund) {
      case (refund, Refund.Event.Asked(amount)) =>
        val transfer = Transfers.transfer(refund, amount * 2)
        try {
          send(Refund(refund, Refund.Command.Settle(transfer)))
          Notices.tell(refund, s"refunded ${amount * 2}")
        } catch { case _: Exception => () }
    }
  }
  val Refunding = puredomain.Model(Refund)(Refunds)
}

// A newer version of `Payback`, which pays twice as much.
object Generous {
  object Payback extends puredomain.Policy(Transfer) {
    val on = from(Refund) {
      case (refund, Refund.Event.Asked(amount)) => send(Transfer(fixtures.Payback.bank, AccountId(refund), amount * 2))
    }
  }
  val Paying = puredomain.Model(Refund, Account, Transfer)(Payback)
}

object Rewarding {
  object Refunds extends puredomain.Policy(Transfers, Notices, Refund, Points) {
    val on = from(Refund) {
      case (refund, Refund.Event.Asked(amount)) =>
        send(Points(refund, Points.Command.Earn(1)))
        send(Refund("bob", Refund.Command.Settle("closed")))
        Notices.tell(refund, s"refunded $amount")
        send(Refund(refund, Refund.Command.Settle(Transfers.transfer(refund, amount))))
    }
  }
  val Refunding = puredomain.Model(Refund, Points)(Refunds)
}

object Recovering {
  object Refunds extends puredomain.Policy(Transfers, Notices, Refund) {
    val on                 = Doubled.Refunds.on
    override val onFailure = Payouts.onFailure
  }
  val Refunding = puredomain.Model(Refund)(Refunds)
}

object Unsure {
  object Refunds extends puredomain.Policy(Transfers, Refund) {
    override val retries   = puredomain.Retries.none
    val on                 = from(Refund) {
      case (refund, Refund.Event.Asked(amount)) if amount >= 10 =>
        send(Refund(refund, Refund.Command.Settle(Transfers.transfer(refund, amount))))
    }
    override val onFailure = from(Refund) {
      case (refund, _) =>
        send(Refund(refund, Refund.Command.Settle("unknown")))
        send(Refund(refund, Refund.Command.Settle("unknown")))
    }
  }
  val Refunding = puredomain.Model(Refund)(Refunds)
}

object Guarded {
  object Refunds extends puredomain.Policy(Transfers, Refund) {
    val on = from(Refund) {
      case (refund, Refund.Event.Asked(amount)) if Transfers.transfer(refund, amount).nonEmpty =>
        send(Refund(refund, Refund.Command.Settle(amount.toString)))
    }
  }
  val Refunding = puredomain.Model(Refund)(Refunds)
}

object Sorry {
  object Refunds extends puredomain.Policy(Transfers, Refund) {
    val on                 = Unsure.Refunds.on
    override val onFailure = from(Refund) {
      case (refund, _) =>
        send(Refund(refund, Refund.Command.Settle("unknown")))
        send(Refund(refund, Refund.Command.Settle("sorry")))
    }
  }
  val Refunding = puredomain.Model(Refund)(Refunds)
}

// A newer version of `Refunds`, which doesn't read the events of `Refund` any more.
object Moved {
  object Refunds extends puredomain.Policy() {
    val on = from(Points) { case _ => () }
  }
  val Refunding = puredomain.Model(Refund, Points)(Refunds)
}
