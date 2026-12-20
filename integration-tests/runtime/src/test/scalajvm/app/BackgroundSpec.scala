package app

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS

import scala.concurrent.duration.DurationInt

import fixtures.*

import crucible.Duration
import crucible.runtime.*

abstract class BackgroundSpec extends RuntimeSuite {
  import Points.Command.Earn
  import WatchedStore.Call

  private val none: Duration   = crucible.seconds(0)
  private val second: Duration = crucible.second(1)

  test("the events of each instance are folded in order and once, by any of the runtimes that share a store") {
    val store   = newStore()
    val nodes   = List.fill(4)(Runtime(Loyalty, store.node()))
    val members = (1 to 10).map(n => s"member $n")
    useRuntimes(nodes*) {
      assertEquals(nodes.head.read(Activity("member 1")), Nil)
      runTogether(members.map(member => () => (1 to 50).foreach(n => nodes(n % 4).send(Points(member, Earn(n)))))): Unit
      members.foreach { member =>
        eventually(nodes.head.read(Earnings(member)), (1 to 50).sum)
        eventually(nodes.last.read(Activity(member)), (1 to 50).map(n => s"earned $n").toList)
        eventually(nodes.last.read(LastChange(member)), "earned 50")
      }
      // None was folded again since.
      members.foreach(member => assertEquals(nodes.head.read(Earnings(member)), (1 to 50).sum))
    }
  }

  // Closes the runtime that `open` opens on `store` during its first call `at`, after `meanwhile`. The call swallows the
  // interruption. It returns how many reads and writes the runtime made.
  private def closeDuring(at: Call, store: WatchedStore, meanwhile: => Unit = ())(open: => AutoCloseable): Int = {
    val gate = new Gate
    store.before = {
      case `at` if gate.reached.getCount > 0 =>
        try gate.pass()
        catch { case _: InterruptedException => () }
    }
    useRuntimes(open) {
      gate.waitUntilReached()
      meanwhile
    }
    store.calls { case Call.Get | Call.Write => }
  }

  test("closing a runtime stops its steps before the work that they take, even if the store swallowed the interruption") {
    for (at <- List(Call.Take, Call.Read)) {
      val store  = newStore()
      val sender = Runtime(Alarms, store.node())
      sender.close()
      sender.send(Alarm("a", Alarm.Command.Set(early = false)), "ann")
      assertEquals(closeDuring(at, store)(Runtime(Alarms, store)), 0)
    }
  }

  test("closing a runtime stops it before it finishes again a task that was given more to do, even if the store swallowed the interruption") {
    val store  = newStore()
    val model  = crucible.Model(Points, Referral, Card)(Activity)
    val sender = Runtime(model, store.node())
    sender.close()
    sender.send(Points("ann", Earn(1))): Unit
    closeDuring(Call.Finish(0), store, meanwhile = sender.send(Points("ann", Earn(2))): Unit)(Runtime(model, store)): Unit
    assertEquals(store.calls { case Call.Finish(_) => }, 1)
  }

  test("closing a runtime stops a fold between two of the keys that it changes, even if the store swallowed the interruption") {
    val store  = newStore()
    val sender = Runtime(Loyalty, store.node())
    sender.close()
    Abort(sender.send(Referral("ann", Referral.Command.Refer(List("bob", "cy"))))): Unit
    assertEquals(closeDuring(Call.Write, store)(Runtime(Loyalty, store)), 2)
  }

  test("closing a runtime stops a rebuild between two pages of a history, even if its view matches none of the events") {
    val store  = newStore()
    val sender = Runtime(RebuildSpec.NoView, store.node())
    sender.close()
    (1 to 250).foreach(n => sender.send(Points("ann", Earn(n))): Unit)
    closeDuring(Call.Read, store)(Runtime(crucible.Model(Points)(Silent), store)): Unit
    assertEquals(store.calls { case Call.Read => }, 1)
  }

  test("a key that the events of many instances change keeps every change") {
    val store = newStore()
    val nodes = List.fill(4)(Runtime(Loyalty, store.node()))
    useRuntimes(nodes*) {
      val referring = (1 to 100).map(n => s"member $n")
      runTogether(
        referring.zipWithIndex.map((member, n) => () => Abort(nodes(n % 4).send(Referral(member, Referral.Command.Refer(List("zoe"))))))
      ): Unit
      eventually(nodes.head.read(Activity("zoe")).sorted, referring.map(member => s"referred by $member").toList.sorted)
    }
  }

  test("events that are folded again after a crash, between two of the keys that they change or after the last one, change each key once") {
    val shared   = newStore()
    val crashing = shared.node()
    def writes   = crashing.calls { case Call.Write => }
    def finishes = crashing.calls { case Call.Finish(_) => }
    crashing.before = {
      case Call.Write if writes == 2       => throw new IOException("crash")
      case Call.Finish(_) if finishes == 1 => throw new IOException("crash")
    }
    val sender   = Runtime(Loyalty, shared)
    sender.close()
    Abort(sender.send(Referral("ann", Referral.Command.Refer(List("bob", "cy"))))): Unit
    useRuntimes(Runtime.withLease(100.millis)(Loyalty, crashing)) {
      eventually(finishes, 2)
      Abort(sender.send(Referral("ann", Referral.Command.Refer(List("dan"))))): Unit
      eventually(sender.read(Activity("dan")), List("referred by ann"))
      eventually(sender.read(Activity("ann")), List("referred bob", "referred cy", "referred dan"))
      assertEquals(List("bob", "cy").map(friend => sender.read(Activity(friend))), List.fill(2)(List("referred by ann")))
    }
    // The first try crashed at its second key, and the second one skipped the key that was done.
    assertEquals(writes, 6)
  }

  test("a scheduled command is sent once when it is due, by one runtime, with the context of the command that scheduled it") {
    val store                                             = newStore()
    val nodes                                             = List.fill(4)(Runtime(Reminders, store.node()))
    val topics                                            = (1 to 40).map(n => s"topic $n").toList
    def start(topic: String, after: Duration, by: String) = Abort(nodes.head.send(Reminder(topic, Reminder.Command.Start(after)), by))
    useRuntimes(nodes*) {
      topics.zipWithIndex.foreach((topic, n) => start(topic, none, if (n % 2 == 0) "ann" else "bob"))
      eventually(nodes.map(_.read(Reminded("ann")).size).distinct, List(20))
      eventually(nodes.map(_.read(Reminded("bob")).size).distinct, List(20))
      val (forAnn, forBob) = topics.zipWithIndex.partitionMap((topic, n) => if (n % 2 == 0) Left(topic) else Right(topic))
      // By the clock of the nodes.
      val sent             = System.currentTimeMillis()
      start("later", second, "cat"): Unit
      eventually(nodes.head.read(Reminded("cat")), List("later"))
      assert(System.currentTimeMillis() - sent >= 1000)
      // The others weren't sent again meanwhile.
      assertEquals(nodes.head.read(Reminded("ann")).sorted, forAnn.sorted)
      assertEquals(nodes.head.read(Reminded("bob")).sorted, forBob.sorted)
    }
  }

  test("a scheduled command that is rejected is sent once, and those after it are still sent") {
    val alarms = Runtime(Alarms, newStore())
    useRuntimes(alarms) {
      alarms.send(Alarm("a", Alarm.Command.Set(early = true)), "ann")
      eventually(alarms.read(Rings("a")), List("ann"))
    }
  }

  test("a command scheduled with a negative delay is sent at once, after those that were due before it") {
    val store  = newStore()
    val sender = Runtime(Alarms, store.node())
    sender.close()
    sender.send(Alarm("a", Alarm.Command.Set(early = false)), "ann")
    sender.send(Alarm("a", Alarm.Command.Set(early = false, after = crucible.hours(-1))), "bob")
    useRuntimes(Runtime(Alarms, store))(eventually(sender.read(Rings("a")), List("ann", "bob")))
  }

  test("a runtime with an older version of a view leaves it the events of an aggregate that only the newer one reads") {
    val store    = newStore()
    val (old, b) = (Runtime(Before.Loyalty, store.node()), Runtime(Loyalty, store.node()))
    b.close()
    useRuntimes(old) {
      Abort(b.send(Card("ann", Card.Command.Block("lost")))): Unit
      b.send(Points("bob", Earn(1))): Unit
      // The events of the card came first.
      eventually(b.read(Activity("bob")), List("earned 1"))
      useRuntimes(Runtime(Loyalty, store.node()))(eventually(b.read(Activity("ann")), List("blocked: lost")))
    }
  }

  test("views that always fail, even with an error that isn't an exception, don't hold back other instances or other views") {
    // What failed can be claimed again at once.
    val faulty = Runtime.withLease(1.milli)(Faulty, newStore())
    useRuntimes(faulty) {
      ("broken" +: (1 to 10).map(n => s"bad $n")).foreach(id => faulty.send(Fault(id, Fault.Command.Divide(1))): Unit)
      faulty.send(Fault("good", Fault.Command.Divide(2))): Unit
      eventually(faulty.read(Fragile("good")), List(50))
      eventually(faulty.read(Solid("bad 1")), List(100))
      assertEquals(faulty.read(Fragile("bad 1")), Nil)
    }
  }

  test("a scheduled command whose instance keeps changing doesn't hold back the others") {
    val shared = newStore()
    val store  = shared.node()
    val other  = Runtime(Reminders, shared)
    other.close()
    Abort(other.send(Reminder("busy", Reminder.Command.Start(none)), "ann")): Unit
    // So that the other one is due after it.
    Thread.sleep(5)
    Abort(other.send(Reminder("quiet", Reminder.Command.Start(none)), "ann")): Unit
    store.before = { case Call.Finish(_) => other.send(Reminder("busy", Reminder.Command.Remind), "bob") }
    useRuntimes(Runtime(Reminders, store))(eventually(other.read(Reminded("ann")), List("quiet")))
  }

  // A runtime that is held before it reads works on the latest values, so only its claim, or the versions that a key of a view
  // has, tell that it is late.
  private def testLate(what: String, at: Call = Call.Get)(body: (WatchedStore, WatchedStore, Gate) => Unit): Unit =
    test(s"a runtime that is late $what changes nothing after another one did it") {
      val shared = newStore()
      val slow   = shared.node()
      val gate   = new Gate
      slow.before = { case call if call == at => gate.pass() }
      body(slow, shared, gate)
    }

  for ((what, at) <- List(("before it reads the values to fold events into", Call.Get), ("between reading a value and writing it", Call.Write)))
    testLate(what, at) { (slow, shared, gate) =>
      // With one view, so that the late one holds the events of the view that is read.
      val model  = crucible.Model(Points, Referral, Card)(Activity)
      val other  = Runtime(model, shared.node())
      other.close()
      def values = other.read(Activity("ann"))
      useRuntimes(Runtime.withLease(100.millis)(model, slow)) {
        other.send(Points("ann", Earn(1))): Unit
        gate.waitUntilReached()
        // An event that the late one didn't take, so that it would lose it by writing what it read.
        other.send(Points("ann", Earn(2))): Unit
        // It can close between writing a value and finishing its claim, which holds the next events for a lease.
        useRuntimes(Runtime.withLease(100.millis)(model, shared))(eventually(values, List("earned 1", "earned 2")))
        // The late one is the only one left to fold this one.
        other.send(Points("ann", Earn(3))): Unit
        gate.open.countDown()
        eventually(values, List("earned 1", "earned 2", "earned 3"))
      }
    }

  testLate("before it reads the state to fire a deadline on") { (slow, shared, gate) =>
    val (a, b) = (Runtime.withLease(100.millis)(Alarms, slow), Runtime(Alarms, shared))
    b.close()
    useRuntimes(a) {
      b.send(Alarm("a", Alarm.Command.Set(early = false)), "ann")
      gate.waitUntilReached()
      val other  = Runtime(Alarms, shared.node())
      useRuntimes(other)(eventually(other.read(Rings("a")), List("ann")))
      val claims = slow.calls { case Call.Take => }
      gate.open.countDown()
      // `a` is done with the deadline when it claims something else, then folds what is left.
      eventually(slow.calls { case Call.Take => } > claims, true)
      b.send(Alarm("b", Alarm.Command.Set(early = false)), "bob")
      eventually(b.read(Rings("b")), List("bob"))
      assertEquals(b.read(Rings("a")), List("ann"))
    }
  }

  for (changed <- List(false, true))
    test(
      s"a runtime that is late with a deadline leaves it to the one that holds it, when its instance ${if (changed) "changed" else "didn't change"}"
    ) {
      val shared          = newStore()
      val (slow, holding) = (shared.node(), shared.node())
      val (late, held)    = (new Gate, new Gate)
      slow.before = { case Call.Finish(_) => late.pass() }
      holding.before = { case Call.Get => held.pass() }
      val other           = Runtime(Alarms, shared)
      other.close()
      other.send(Alarm("a", Alarm.Command.Set(early = false)), "ann")
      // Enough to take the deadline again, if it could, and to fold what it did.
      def waitForTakes()  = {
        val takes = slow.calls { case Call.Take => }
        eventually(slow.calls { case Call.Take => } >= takes + 4, true)
      }
      val before          = if (changed) List("bob") else Nil
      useRuntimes(Runtime.withLease(100.millis)(Alarms, slow)) {
        late.waitUntilReached()
        useRuntimes(Runtime(Alarms, holding)) {
          held.waitUntilReached()
          if (changed) other.send(Alarm("a", Alarm.Command.Ring), "bob")
          late.open.countDown()
          waitForTakes()
          assertEquals(other.read(Rings("a")), before)
          held.open.countDown()
          eventually(other.read(Rings("a")), before :+ "ann")
          waitForTakes()
          assertEquals(other.read(Rings("a")), before :+ "ann")
        }
      }
    }

  test("the events that waited while no runtime ran are folded in order, a part at a time") {
    val store = newStore()
    val a     = Runtime(Loyalty, store.node())
    a.close()
    (1 to 250).foreach { n =>
      a.send(Points("ann", Earn(n))): Unit
      Abort(a.send(Referral("bob", Referral.Command.Refer(List(s"friend $n"))))): Unit
    }
    useRuntimes(Runtime(Loyalty, store)) {
      eventually(a.read(Activity("ann")), (1 to 250).map(n => s"earned $n").toList)
      eventually(a.read(Earnings("ann")), (1 to 250).sum)
      eventually(a.read(Activity("bob")), (1 to 250).map(n => s"referred friend $n").toList)
    }
    // Only the events of an aggregate that keeps no history are removed.
    assertEquals(store.calls { case Call.Finish(100) => }, 2)
  }

  test("an event that is emitted while those before it are folded is folded after them") {
    val store  = newStore()
    val sender = Runtime(RebuildSpec.First, store.node())
    sender.close()
    store.before = { case Call.Finish(_) if store.calls { case Call.Finish(_) => } == 1 => sender.send(Points("ann", Earn(2))): Unit }
    useRuntimes(Runtime(RebuildSpec.First, store)) {
      sender.send(Points("ann", Earn(1))): Unit
      eventually(sender.read(Earnings("ann")), 3)
    }
  }

  test("closing a runtime stops its work at once, even when the store doesn't answer, and another runtime does it") {
    val shared = newStore()
    val stuck  = shared.node()
    stuck.before = { case Call.Finish(_) => Thread.sleep(60000) }
    val a      = Runtime.withLease(100.millis)(Loyalty, stuck)
    a.send(Points("ann", Earn(1))): Unit
    eventually(stuck.calls { case Call.Finish(_) => }, 1)
    a.close()
    val claims = stuck.calls { case Call.Take => }
    a.close()
    a.send(Points("ann", Earn(2))): Unit
    val b      = Runtime(Loyalty, shared)
    useRuntimes(b)(eventually(b.read(Earnings("ann")), 3))
    assertEquals(stuck.calls { case Call.Take => }, claims)
  }

  test("the background work goes on after the store was down") {
    val store   = newStore()
    val loyalty = Runtime(Loyalty, store)
    useRuntimes(loyalty) {
      loyalty.send(Points("ann", Earn(1))): Unit
      eventually(loyalty.read(Earnings("ann")), 1)
      store.before = WatchedStore.down
      val claims = store.calls { case Call.Take => }
      // The first of them was refused, since the second one comes after it.
      eventually(store.calls { case Call.Take => } >= claims + 2, true)
      store.before = PartialFunction.empty
      loyalty.send(Points("ann", Earn(2))): Unit
      eventually(loyalty.read(Earnings("ann")), 3)
    }
  }
}

/**
  * Where an operation waits until a test lets it pass.
  */
final private class Gate {
  val reached = new CountDownLatch(1)
  val open    = new CountDownLatch(1)

  def waitUntilReached(): Unit = if (!reached.await(10, SECONDS)) throw new AssertionError("nothing came to the gate")

  def pass(): Unit = {
    reached.countDown()
    open.await()
  }
}

/**
  * A view that matches no event of the tests.
  */
object Silent extends crucible.View[String, Int] {
  def initial = 0
  val on      = from(Points) { case ("nobody", _) => at("nobody")(_ + 1) }
}

/**
  * An older version of `Activity`, which doesn't read the events of every aggregate that the newer one does.
  */
object Before {
  object Activity extends crucible.View[String, List[String]] {
    def initial = Nil
    val on      = from(Points) { case (member, Points.Event.Earned(points)) => at(member)(_ :+ s"earned $points") }
  }
  val Loyalty = crucible.Model(Points, Card)(Activity)
}
