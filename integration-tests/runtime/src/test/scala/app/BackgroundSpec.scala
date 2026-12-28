package app

import java.io.IOException
import java.util.concurrent.{CyclicBarrier, FutureTask}
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}

import scala.concurrent.duration.DurationInt
import scala.util.Try
import scala.util.chaining.*

import fixtures.*

import puredomain.Duration
import puredomain.runtime.*

abstract class BackgroundSpec extends RuntimeSuite {
  import Points.Command.Earn
  import WatchedStore.Call

  private val none: Duration   = puredomain.seconds(0)
  private val second: Duration = puredomain.second(1)

  // With one view, so that a test knows which one a runtime folds.
  private val Activities                   = puredomain.Model(Points, Referral, Card)(Activity)
  private given FormatsOf[Activities.type] = Formats.derived

  private def refer(runtime: Runtime[Activities.type], member: String, friend: String): Unit =
    Abort(runtime.send(Referral(member, Referral.Command.Refer(List(friend))))): Unit

  test("the events of each instance are folded in order and once, by any of the runtimes that share a store") {
    val store   = newStore()
    val nodes   = List.fill(4)(Runtime(Loyalty, store.node()))
    val members = (1 to 5).map(n => s"member $n")
    useRuntimes(nodes*) {
      assertEquals(nodes.head.read(Activity("member 1")), Nil)
      runTogether(members.map(member => () => (1 to 20).foreach(n => nodes(n % 4).send(Points(member, Earn(n)))))): Unit
      members.foreach { member =>
        eventually(nodes.head.read(Earnings(member)), (1 to 20).sum)
        eventually(nodes.last.read(Activity(member)), (1 to 20).map(n => s"earned $n").toList)
        eventually(nodes.last.read(LastChange(member)), "earned 20")
      }
    }
  }

  // Closes the runtime that `open` opens on `store` during its first call `at`, after `meanwhile`. The call swallows
  // the interruption. Returns how many calls the runtime made after this one, besides those that look for work and that
  // give it back.
  private def closeDuring(at: Call, store: WatchedStore, meanwhile: => Unit = ())(open: => AutoCloseable): Int = {
    def calls  = store.calls { case call if call != Call.Take && call != Call.Sweep && call != Call.Renew => }
    val gate   = new Gate
    store.before = { case `at` if !gate.isReached => gate.passInterrupted() }
    val before = useRuntimes(open) {
      gate.waitUntilReached()
      meanwhile
      calls
    }
    calls - before
  }

  test("closing a runtime stops its steps before the work that they take, even if the store swallowed the interruption, and another one does it") {
    for (at <- List(Call.Take, Call.Read)) {
      val store  = newStore()
      val sender = Runtime(Alarms, store.node()).tap(_.close())
      sender.send(Alarm("a", Alarm.Command.Set(early = false)), "ann")
      assertEquals(closeDuring(at, store)(Runtime.withLease(longLease)(Alarms, store)), 0)
      useRuntimes(Runtime(Alarms, store.node()))(eventually(sender.read(Rings("a")), List("ann")))
    }
  }

  test("a runtime that is closed while it takes work gives it back") {
    val (store, gate) = (newStore(), new Gate)
    val sender        = Runtime(Alarms, store.node()).tap(_.close())
    sender.send(Alarm("a", Alarm.Command.Set(early = false)), "ann")
    store.before = { case Call.Take => gate.pass() }
    val closed        = Runtime.withLease(longLease)(Alarms, store)
    gate.waitUntilReached()
    val (thread, end) = start(closed.close())
    waitUntilParked(thread)
    gate.open()
    end.get(10, SECONDS)
    assertEquals((store.claims, store.isHolding), (1, false))
    useRuntimes(Runtime(Alarms, store.node()))(eventually(sender.read(Rings("a")), List("ann")))
  }

  test("closing a runtime stops it before it finishes again a task that was given more to do, even if the store swallowed the interruption") {
    val store  = newStore()
    val sender = Runtime(Activities, store.node()).tap(_.close())
    sender.send(Points("ann", Earn(1))): Unit
    assertEquals(closeDuring(Call.Finish(0), store, meanwhile = sender.send(Points("ann", Earn(2))): Unit)(Runtime(Activities, store)), 0)
  }

  test(
    "closing a runtime stops a rebuild before it folds what it has read, even if the store swallowed the interruption, and another one continues it"
  ) {
    val store  = newStore()
    val sender = Runtime(RebuildSpec.NoView, store.node()).tap(_.close())
    sender.send(Points("ann", Earn(1))): Unit
    assertEquals(closeDuring(Call.Read, store)(Runtime.withLease(longLease)(RebuildSpec.First, store)), 0)
    val after  = Runtime(RebuildSpec.First, store.node())
    useRuntimes(after)(eventually(Try(after.read(Earnings("ann"))).toOption, Some(1)))
  }

  test("a key that two runtimes change at the same time, for the events of two instances, keeps both changes") {
    val store           = newStore()
    val sender          = Runtime(Activities, store.node()).tap(_.close())
    val (first, second) = (store.node(), store.node())
    val steps           = new Gate
    // The two runtimes meet here before their first write, when each has read the value.
    val reads           = new CyclicBarrier(2, () => steps.open())
    List(first, second).foreach { store =>
      val isFirst = new AtomicBoolean(true)
      store.before = {
        case Call.Finish(_) if isFirst.getAndSet(false) => reads.await(10, SECONDS): Unit
        // Leaves the event of the other instance to the other runtime.
        case Call.Take if store.isHolding               => steps.pass()
      }
    }
    refer(sender, "ann", "zoe")
    useRuntimes(Runtime.withLease(longLease)(Activities, first)) {
      eventually(first.isHolding, true)
      refer(sender, "bob", "zoe")
      useRuntimes(Runtime.withLease(longLease)(Activities, second)) {
        eventually(sender.read(Activity("zoe")).sorted, List("referred by ann", "referred by bob"))
      }
    }
  }

  test("the events of many instances that change the same key at once all change it, without a conflict inside a runtime") {
    val store   = newStore()
    val sender  = Runtime(Activities, store.node()).tap(_.close())
    val members = (1 to 50).map(n => s"member $n").toList
    members.foreach(refer(sender, _, "zoe"))
    useRuntimes(Runtime.withLease(longLease)(Activities, store)) {
      eventually(sender.read(Activity("zoe")).sorted, members.map(member => s"referred by $member").sorted)
    }
    assertEquals(store.calls { case Call.Write | Call.Finish(_) => }, 50)
  }

  test("closing a runtime stops the views that wait to change the same key, and another one does their work") {
    val (store, gate) = (newStore(), new Gate)
    val sender        = Runtime(Activities, store.node()).tap(_.close())
    val members       = (1 to 5).map(n => s"member $n").toList
    members.foreach(refer(sender, _, "zoe"))
    store.before = { case Call.Finish(_) => gate.pass() }
    useRuntimes(Runtime.withLease(longLease)(Activities, store)) {
      gate.waitUntilReached()
      eventually(store.claims, 5)
    }
    assertEquals(store.calls { case Call.Get => }, 1)
    useRuntimes(Runtime(Activities, store.node())) {
      eventually(sender.read(Activity("zoe")).sorted, members.map(member => s"referred by $member"))
    }
  }

  test("the scheduled commands of two instances are sent at the same time, and so are their events folded") {
    val store  = newStore()
    val sender = Runtime(Alarms, store.node()).tap(_.close())
    List("a", "b").foreach(id => sender.send(Alarm(id, Alarm.Command.Set(early = false)), "ann"))
    // Each command and each fold calls `Get` once, and waits here for that of the other instance.
    val reads  = new CyclicBarrier(2)
    store.before = { case Call.Get => reads.await(10, SECONDS): Unit }
    useRuntimes(Runtime.withLease(longLease)(Alarms, store)) {
      eventually(List("a", "b").map(id => sender.read(Rings(id))), List.fill(2)(List("ann")))
    }
  }

  test("events that are folded again after a crash change each key once") {
    val shared   = newStore()
    val crashing = shared.node()
    val crashed  = new AtomicBoolean(false)
    crashing.crashBeforeNextFinish(crashed)
    val sender   = Runtime(Loyalty, shared).tap(_.close())
    Abort(sender.send(Referral("ann", Referral.Command.Refer(List("bob", "cy"))))): Unit
    useRuntimes(Runtime(Loyalty, crashing)) {
      eventually(crashed.get, true)
      crashing.endLeases()
      Abort(sender.send(Referral("ann", Referral.Command.Refer(List("dan"))))): Unit
      eventually(sender.read(Activity("dan")), List("referred by ann"))
      eventually(sender.read(Activity("ann")), List("referred bob", "referred cy", "referred dan"))
      assertEquals(List("bob", "cy").map(friend => sender.read(Activity(friend))), List.fill(2)(List("referred by ann")))
    }
  }

  test("a scheduled command is sent once when it is due, by one runtime, with the context of the command that scheduled it") {
    val store                                             = newStore()
    val nodes                                             = List.fill(4)(Runtime(Reminders, store.node()))
    val topics                                            = (1 to 20).map(n => s"topic $n").toList
    def start(topic: String, after: Duration, by: String) = Abort(nodes.head.send(Reminder(topic, Reminder.Command.Start(after)), by))
    useRuntimes(nodes*) {
      topics.zipWithIndex.foreach((topic, n) => start(topic, none, if (n % 2 == 0) "ann" else "bob"))
      eventually(nodes.map(_.read(Reminded("ann")).size).distinct, List(10))
      eventually(nodes.map(_.read(Reminded("bob")).size).distinct, List(10))
      val (forAnn, forBob) = topics.zipWithIndex.partitionMap((topic, n) => if (n % 2 == 0) Left(topic) else Right(topic))
      // The nodes count the delay from this clock.
      val sent             = System.currentTimeMillis()
      start("later", second, "cat"): Unit
      eventually(nodes.head.read(Reminded("cat")), List("later"))
      assert(System.currentTimeMillis() - sent >= 1000)
      // The other reminders weren't sent again meanwhile.
      assertEquals(nodes.head.read(Reminded("ann")).sorted, forAnn.sorted)
      assertEquals(nodes.head.read(Reminded("bob")).sorted, forBob.sorted)
    }
  }

  // Runs `body` once a command of cy to an instance waits for one of bob, and a scheduled command of ann after it.
  private def testTurns(name: String)(body: (WatchedStore, Gate, Runtime[Alarms.type], List[FutureTask[Unit]]) => Unit): Unit = test(name) {
    val (store, gate)    = (newStore(), new Gate)
    val sender           = Runtime(Alarms, store.node()).tap(_.close())
    store.before = { case Call.Write if !gate.isReached => gate.pass() }
    val alarms           = Runtime.withLease(longLease)(Alarms, store)
    def ring(by: String) = start(alarms.send(Alarm("a", Alarm.Command.Ring), by))
    useRuntimes(alarms) {
      val bob   = ring("bob")
      gate.waitUntilReached()
      val cy    = ring("cy")
      waitUntilParked(cy.thread)
      sender.send(Alarm("a", Alarm.Command.Set(early = false)), "ann")
      eventually(store.isHolding, true)
      // The runtime pauses between two of these takes, so the scheduled command is in line by then.
      val takes = store.calls { case Call.Take => }
      eventually(store.calls { case Call.Take => } >= takes + 2, true)
      body(store, gate, alarms, List(bob.result, cy.result))
    }
  }

  testTurns("a scheduled command takes its turn in line with the other commands of its instance") { (_, gate, alarms, rings) =>
    val dan = start(alarms.send(Alarm("a", Alarm.Command.Ring), "dan"))
    waitUntilParked(dan.thread)
    gate.open()
    (dan.result :: rings).foreach(_.get(10, SECONDS))
    eventually(alarms.read(Rings("a")), List("bob", "cy", "ann", "dan"))
  }

  testTurns("closing a runtime stops a scheduled command that waits for its turn, and another runtime sends it") { (store, gate, alarms, rings) =>
    alarms.close()
    gate.open()
    rings.foreach(_.get(10, SECONDS))
    useRuntimes(Runtime(Alarms, store.node()))(eventually(alarms.read(Rings("a")), List("bob", "cy", "ann")))
  }

  test("commands that another runtime schedules to a busy instance again and again don't hold back those of another instance") {
    val (store, gate) = (newStore(), new Gate)
    val other         = Runtime(Alarms, store.node()).tap(_.close())
    store.before = { case Call.Write if !gate.isReached => gate.pass() }
    val alarms        = Runtime.withLease(longLease)(Alarms, store)
    val names         = (1 to 17).map(n => s"ann $n").toList
    useRuntimes(alarms) {
      val bob = start(alarms.send(Alarm("busy", Alarm.Command.Ring), "bob")).result
      gate.waitUntilReached()
      names.foreach(name => other.send(Alarm("busy", Alarm.Command.Set(early = false)), name))
      other.send(Alarm("quiet", Alarm.Command.Set(early = false)), "cy")
      eventually(other.read(Rings("quiet")), List("cy"))
      gate.open()
      bob.get(10, SECONDS)
      eventually(other.read(Rings("busy")), "bob" :: names)
    }
  }

  test("a command that another runtime schedules while the instance sends one is sent right after it") {
    val (store, gate) = (newStore(), new Gate)
    val other         = Runtime(Alarms, store.node()).tap(_.close())
    store.before = { case Call.Finish(_) => gate.pass() }
    other.send(Alarm("a", Alarm.Command.Set(early = false)), "ann")
    useRuntimes(Runtime.withLease(longLease)(Alarms, store)) {
      gate.waitUntilReached()
      other.send(Alarm("a", Alarm.Command.Set(early = false)), "bob")
      gate.open()
      eventually(other.read(Rings("a")), List("ann", "bob"))
    }
  }

  test("commands that a runtime with a late clock schedules don't wait for the lease of one that handles the others of the instance") {
    val (store, gate)  = (newStore(), new Gate)
    val time           = new AtomicLong(0)
    def open(at: Long) = Runtime.withClock(() => at)(Alarms, store.node()).tap(_.close())
    store.before = { case Call.Finish(_) if !gate.isReached => gate.pass() }
    open(at = 2000).send(Alarm("a", Alarm.Command.Set(early = false)), "ann")
    useRuntimes(Runtime.withClock(() => time.get)(Alarms, store)) {
      gate.waitUntilReached()
      open(at = 1000).send(Alarm("a", Alarm.Command.Set(early = false)), "bob")
      gate.open()
      time.set(2000)
      eventually(open(at = 0).read(Rings("a")), List("bob", "ann"), within = 5.seconds)
    }
  }

  test("a scheduled command that is rejected doesn't hold back those after it") {
    val alarms = Runtime(Alarms, newStore())
    useRuntimes(alarms) {
      alarms.send(Alarm("a", Alarm.Command.Set(early = true)), "ann")
      eventually(alarms.read(Rings("a")), List("ann"))
    }
  }

  test("a scheduled command that throws, even an error that isn't an exception, is tried again after 10 seconds, and the others run meanwhile") {
    val time   = new AtomicLong(0)
    val faulty = Runtime.withClock(() => time.get)(Faulty, newStore())
    useRuntimes(faulty) {
      faulty.send(Fault("a", Fault.Command.ShareLater))
      eventually(faulty.read(Solid("a")), List(25))
      time.set(9_999)
      // The commands that this one schedules run, and the first share isn't due yet.
      faulty.send(Fault("a", Fault.Command.ShareLater))
      eventually(faulty.read(Solid("a")), List(25, 100, 25))
      time.set(10_000)
      eventually(faulty.read(Solid("a")), List(25, 100, 25, 33))
    }
  }

  test("a command scheduled by an older version of the code, and that the newer one can't read, stays late and doesn't hold back the others") {
    val store  = newStore()
    val old    = Runtime(Before.Alarms, store.node()).tap(_.close())
    old.send(Before.Alarm("a", Before.Alarm.Command.Snooze), "ann")
    val alarms = Runtime(Alarms, store)
    useRuntimes(alarms) {
      alarms.send(Alarm("a", Alarm.Command.Set(early = false)), "bob")
      eventually(alarms.read(Rings("a")), List("bob"))
      eventually(alarms.lag(Alarm) >= 500.millis, true, within = 5.seconds)
    }
  }

  test("a scheduled command that the store fails to save is still due, and is sent once its lease ends") {
    val store   = newStore()
    val crashed = new AtomicBoolean(false)
    store.crashBeforeNextFinish(crashed)
    val alarms  = Runtime(Alarms, store)
    useRuntimes(alarms) {
      alarms.send(Alarm("a", Alarm.Command.Set(early = false)), "ann")
      eventually(crashed.get, true)
      store.endLeases()
      eventually(alarms.read(Rings("a")), List("ann"))
    }
  }

  test("a command scheduled with a negative delay is sent at once, after those that were due before it") {
    val store  = newStore()
    val sender = Runtime(Alarms, store.node()).tap(_.close())
    sender.send(Alarm("a", Alarm.Command.Set(early = false)), "ann")
    sender.send(Alarm("a", Alarm.Command.Set(early = false, after = puredomain.hours(-1))), "bob")
    useRuntimes(Runtime(Alarms, store))(eventually(sender.read(Rings("a")), List("ann", "bob")))
  }

  test("a runtime with an older version of a view leaves it the events of an aggregate that only the newer one reads") {
    val store    = newStore()
    val (old, b) = (Runtime(Before.Loyalty, store.node()), Runtime(Loyalty, store.node()))
    b.close()
    useRuntimes(old) {
      Abort(b.send(Card("ann", Card.Command.Block("lost")))): Unit
      b.send(Points("bob", Earn(1))): Unit
      // The card was blocked first, so the older runtime has had time to take its event.
      eventually(b.read(Activity("bob")), List("earned 1"))
      useRuntimes(Runtime(Loyalty, store.node()))(eventually(b.read(Activity("ann")), List("blocked: lost")))
    }
  }

  test("views that always fail, even with an error that isn't an exception, don't hold back other instances or other views") {
    val store  = newStore()
    val faulty = Runtime.withLease(longLease)(Faulty, store)
    val ids    = "broken" :: (1 to 40).map(n => s"bad $n").toList
    useRuntimes(faulty) {
      ids.foreach(id => faulty.send(Fault(id, Fault.Command.Divide(1))): Unit)
      faulty.send(Fault("good", Fault.Command.Divide(2))): Unit
      eventually(faulty.read(Fragile("good")), List(50))
      eventually(ids.map(id => faulty.read(Solid(id))).distinct, List(List(100)))
      // They are then taken again, and fail again.
      val claims = store.claims
      store.endLeases()
      eventually(store.claims >= claims + ids.size, true)
      faulty.send(Fault("good", Fault.Command.Divide(4))): Unit
      eventually(faulty.read(Fragile("good")), List(50, 25))
      assertEquals(ids.map(id => faulty.read(Fragile(id))).distinct, List(Nil))
    }
  }

  test("a scheduled command whose instance keeps changing doesn't hold back the others") {
    val shared                     = newStore()
    val store                      = shared.node()
    val other                      = Runtime(Reminders, shared).tap(_.close())
    def start(topic: String): Unit = Abort(other.send(Reminder(topic, Reminder.Command.Start(none)), "ann")): Unit
    start("busy")
    val isFirst                    = new AtomicBoolean(true)
    store.before = {
      case Call.Finish(_) =>
        // The other reminder must be due after this one.
        if (isFirst.getAndSet(false)) start("quiet")
        other.send(Reminder("busy", Reminder.Command.Remind), "bob")
    }
    useRuntimes(Runtime.withLease(longLease)(Reminders, store))(eventually(other.read(Reminded("ann")), List("quiet")))
  }

  // Waits until the runtime of `store` has tried to release a deadline that another runtime has taken, which is the last
  // thing that it does with it.
  private def waitUntilReleased(store: WatchedStore)(using munit.Location): Unit =
    eventually(store.calls { case Call.Write => } > 0 && store.isIdle, true)

  private val get: PartialFunction[Call, Any]    = { case Call.Get => }
  private val finish: PartialFunction[Call, Any] = { case Call.Finish(_) => }

  // When the late runtime is held before it reads, it then reads the latest values, and only its claim tells that it is
  // late. It takes nothing else until `steps` opens, or it could take the same work again.
  private def testLate(name: String, at: PartialFunction[Call, Any] = get)(
    body: (WatchedStore, WatchedStore, Gate, Gate) => Unit
  ): Unit =
    test(name) {
      val shared        = newStore()
      val slow          = shared.node()
      val (gate, steps) = (new Gate, new Gate)
      slow.before = {
        case call if at.isDefinedAt(call) => gate.pass()
        case Call.Take if slow.isHolding  => steps.pass()
      }
      body(slow, shared, gate, steps)
    }

  for ((what, at) <- List(("before it reads the values to fold events into", get), ("between reading a value and writing it", finish)))
    testLate(s"a runtime that is late $what changes nothing after another one did it", at) { (slow, shared, gate, steps) =>
      val other  = Runtime(Activities, shared.node()).tap(_.close())
      def values = other.read(Activity("ann"))
      useRuntimes(Runtime(Activities, slow)) {
        other.send(Points("ann", Earn(1))): Unit
        gate.waitUntilReached()
        // If the late runtime wrote its values, this event would be lost, or the first one would be folded twice.
        other.send(Points("ann", Earn(2))): Unit
        slow.endLeases()
        useRuntimes(Runtime(Activities, shared))(eventually(values, List("earned 1", "earned 2")))
        // Only the late runtime is left to fold this event.
        other.send(Points("ann", Earn(3))): Unit
        List(gate, steps).foreach(_.open())
        eventually(values, List("earned 1", "earned 2", "earned 3"))
      }
    }

  testLate("a runtime that is late before it fires a deadline changes nothing after another one did it") { (slow, shared, gate, steps) =>
    val (a, b) = (Runtime(Alarms, slow), Runtime(Alarms, shared))
    b.close()
    useRuntimes(a) {
      b.send(Alarm("a", Alarm.Command.Set(early = false)), "ann")
      gate.waitUntilReached()
      slow.endLeases()
      val other = Runtime(Alarms, shared.node())
      useRuntimes(other)(eventually(other.read(Rings("a")), List("ann")))
      List(gate, steps).foreach(_.open())
      waitUntilReleased(slow)
      b.send(Alarm("b", Alarm.Command.Set(early = false)), "bob")
      eventually(b.read(Rings("b")), List("bob"))
      // The late deadline, then the new one and its event.
      assertEquals((slow.claims, b.read(Rings("a"))), (3, List("ann")))
    }
  }

  testLate("a deadline that is scheduled while another one fires waits for it, then a second runtime can send both, each once") {
    (slow, shared, gate, steps) =>
      val other = Runtime(Alarms, shared.node()).tap(_.close())
      other.send(Alarm("a", Alarm.Command.Set(early = false)), "ann")
      useRuntimes(Runtime.withLease(longLease)(Alarms, slow)) {
        gate.waitUntilReached()
        other.send(Alarm("a", Alarm.Command.Set(early = false)), "bob")
        useRuntimes(Runtime(Alarms, shared)) {
          // It leaves both to the first runtime, whose lease goes on.
          other.send(Alarm("c", Alarm.Command.Set(early = false)), "dan")
          eventually(other.read(Rings("c")), List("dan"))
          assertEquals(other.read(Rings("a")), Nil)
          slow.endLeases()
          eventually(other.read(Rings("a")), List("ann", "bob"))
          List(gate, steps).foreach(_.open())
          waitUntilReleased(slow)
          other.send(Alarm("b", Alarm.Command.Set(early = false)), "cy")
          eventually(other.read(Rings("b")), List("cy"))
          assertEquals(other.read(Rings("a")), List("ann", "bob"))
        }
      }
  }

  for (changed <- List(false, true))
    testLate(
      s"a runtime that is late with a deadline leaves it to the one that holds it, when its instance ${if (changed) "changed" else "didn't change"}",
      finish
    ) { (slow, shared, late, steps) =>
      val (holding, held)         = (shared.node(), new Gate)
      holding.before = {
        case Call.Get                       => held.pass()
        // Leaves the other alarm to the late runtime.
        case Call.Take if holding.isHolding => held.pass()
      }
      val other                   = Runtime(Alarms, shared).tap(_.close())
      other.send(Alarm("a", Alarm.Command.Set(early = false)), "ann")
      // The stores take the key that is due first. Once this alarm has rung, a runtime has also taken the first one if it
      // was still due, which makes one more claim.
      def ringAnother(id: String) = {
        other.send(Alarm(id, Alarm.Command.Set(early = false)), "cy")
        eventually(other.read(Rings(id)), List("cy"))
        slow.claims + holding.claims
      }
      val before                  = if (changed) List("bob") else Nil
      useRuntimes(Runtime(Alarms, slow)) {
        late.waitUntilReached()
        slow.endLeases()
        useRuntimes(Runtime(Alarms, holding)) {
          held.waitUntilReached()
          if (changed) other.send(Alarm("a", Alarm.Command.Ring), "bob")
          List(late, steps).foreach(_.open())
          waitUntilReleased(slow)
          eventually(other.read(Rings("a")), before)
          // Each alarm and each event is taken once, and the late alarm twice.
          assertEquals((ringAnother("b"), other.read(Rings("a"))), (4 + before.size, before))
          held.open()
          eventually(other.read(Rings("a")), before :+ "ann")
          assertEquals((ringAnother("c"), other.read(Rings("a"))), (7 + before.size, before :+ "ann"))
        }
      }
    }

  test("the events that waited while no runtime ran are folded in order, a part at a time") {
    val store = newStore()
    val a     = Runtime(Loyalty, store.node()).tap(_.close())
    (1 to 201).foreach { n =>
      a.send(Points("ann", Earn(n))): Unit
      Abort(a.send(Referral("bob", Referral.Command.Refer(List(s"friend $n"))))): Unit
    }
    useRuntimes(Runtime.withLease(longLease)(Loyalty, store)) {
      eventually(a.read(Activity("ann")), (1 to 201).map(n => s"earned $n").toList)
      eventually(a.read(Earnings("ann")), (1 to 201).sum)
      eventually(a.read(Activity("bob")), (1 to 201).map(n => s"referred friend $n").toList)
    }
    // Only the events of an aggregate that keeps no history are removed.
    assertEquals(store.calls { case Call.Finish(100 | 200) => }, 2)
  }

  test("an event that is emitted while those before it are folded is folded after them") {
    val store  = newStore()
    val sender = Runtime(Activities, store.node()).tap(_.close())
    store.before = { case Call.Finish(_) if store.calls { case Call.Finish(_) => } == 1 => sender.send(Points("ann", Earn(2))): Unit }
    useRuntimes(Runtime.withLease(longLease)(Activities, store)) {
      sender.send(Points("ann", Earn(1))): Unit
      eventually(sender.read(Activity("ann")), List("earned 1", "earned 2"))
    }
  }

  test("closing a runtime stops its work at once, even when the store doesn't answer, and another runtime does it") {
    val (stuck, gate) = (newStore(), new Gate)
    stuck.before = { case Call.Finish(_) => gate.pass() }
    val a             = Runtime.withLease(longLease)(Activities, stuck)
    useRuntimes(a) {
      a.send(Points("ann", Earn(1))): Unit
      gate.waitUntilReached()
    }
    val takes         = stuck.calls { case Call.Take => }
    a.close()
    a.send(Points("ann", Earn(2))): Unit
    val b             = Runtime(Activities, stuck.node())
    useRuntimes(b)(eventually(b.read(Activity("ann")), List("earned 1", "earned 2")))
    assertEquals(stuck.calls { case Call.Take => }, takes)
  }

  test("the background work goes on after the store was down") {
    val store   = newStore()
    val loyalty = Runtime(Loyalty, store)
    useRuntimes(loyalty) {
      loyalty.send(Points("ann", Earn(1))): Unit
      eventually(loyalty.read(Earnings("ann")), 1)
      val isRefused = new AtomicBoolean(false)
      store.before = {
        case Call.Take =>
          isRefused.set(true)
          throw new IOException("connection refused")
      }
      eventually(isRefused.get, true)
      store.before = PartialFunction.empty
      loyalty.send(Points("ann", Earn(2))): Unit
      eventually(loyalty.read(Earnings("ann")), 3)
    }
  }
}

// An older version of `Activity`, which reads the events of fewer aggregates, and one of `Alarm`, which schedules a
// command that was removed since.
object Before {
  object Activity extends puredomain.View[String, List[String]] {
    def initial = Nil
    val on      = from(Points) { case (member, Points.Event.Earned(points)) => at(member)(_ :+ s"earned $points") }
  }
  val Loyalty = puredomain.Model(Points, Card)(Activity)

  object Alarm extends puredomain.Aggregate[String, String] {
    type State = Unit

    enum Command[+E, +A] {
      case Snooze extends Command[Nothing, Unit]
    }

    def initial: State = ()

    def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
      case Command.Snooze => schedule(puredomain.seconds(0))(Command.Snooze)
    }
  }
  val Alarms = puredomain.Model(Alarm)
}
