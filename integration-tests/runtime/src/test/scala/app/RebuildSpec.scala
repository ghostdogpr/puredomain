package app

import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}

import scala.util.chaining.*

import fixtures.*

import puredomain.{EventId, Model, Page, Subscriber, Transaction, View}
import puredomain.runtime.*

abstract class RebuildSpec extends RuntimeSuite {
  import Points.Command.Earn
  import RebuildSpec.*
  import WatchedStore.Call

  private def earn[W <: Subscriber](runtime: Runtime[? <: Model[Points.type, W]], member: String, points: Range): Unit =
    points.foreach(n => runtime.send(Points(member, Earn(n))): Unit)

  private def earnAll(store: WatchedStore, members: List[String], points: Int): Unit =
    Runtime(Model(Points, EarnAll), store.node()).tap(_.close()).send(EarnAll(members, points))

  private def earned(points: Range): List[String] = points.map(n => s"earned $n").toList

  test("a view that is added to a model is filled from the history, and can't be read before") {
    val (store, gate) = (newStore(), new Gate)
    val before        = Runtime(NoView, store.node())
    earn(before, "ann", 1 to 101)
    earn(before, "bob", 1 to 3)
    store.before = { case Call.Take => gate.pass() }
    val after         = Runtime(First, store)
    useRuntimes(before, after) {
      assertEquals(intercept[RebuildInProgress](after.read(Earnings("ann"))).view, "Earnings")
      assertEquals(intercept[RebuildInProgress](after.read(Earnings.newest(1))).view, "Earnings")
      gate.open()
      eventually(filled(after.read(Earnings("ann"))), Some((1 to 101).sum))
      assertEquals(after.read(Earnings("bob")), 6)
      earn(after, "bob", 4 to 4)
      eventually(after.read(Earnings("bob")), 10)
    }
  }

  test("a rebuild that a runtime leaves in the middle goes on from there in another one, and folds each event once") {
    val store   = newStore()
    // A rebuild goes through 100 instances at a time.
    val members = (1 to 110).map(n => s"member $n").toList
    (1 to 2).foreach(n => earnAll(store, members, n))
    val (a, b)  = (store.node(), store.node())
    crashAfter(105, a)(Runtime(Newer.Model, a))
    val after   = Runtime(Newer.Model, b)
    useRuntimes(after) {
      eventually(members.map(member => filled(after.read(Newer.Earnings(member)))).distinct, List(Some(earned(1 to 2))))
      assertEquals(b.calls { case Call.Read => }, 5)
      assertEquals(b.calls { case Call.Finish(_) => }, 5)
    }
  }

  test("commands that are sent during a rebuild are folded once, in order") {
    val store   = newStore()
    val before  = Runtime(NoView, store).tap(_.close())
    val members = List("member 1", "member 2")
    val quiet   = members.map(member => s"quiet $member")
    quiet.zip(members).foreach { (one, other) =>
      earn(before, one, 1 to 3)
      earn(before, other, 1 to 101)
    }
    val stores  = List.fill(3)(store.node())
    val gate    = new Gate
    stores.foreach(_.before = { case Call.Take => gate.pass() })
    val nodes   = stores.map(Runtime(Newer.Model, _))
    useRuntimes(nodes*) {
      val sends = (members :+ "new").zip(nodes).map((member, node) => () => earn(node, member, 102 to 110))
      runTogether(sends :+ (() => gate.open())): Unit
      eventually(members.map(member => filled(nodes.head.read(Newer.Earnings(member)))).distinct, List(Some(earned(1 to 110))))
      eventually(nodes.head.read(Newer.Earnings("new")), earned(102 to 110))
      // Only the rebuild folds these events, which change the same key as the others.
      assertEquals(quiet.map(member => nodes.head.read(Newer.Earnings(member))).distinct, List(earned(1 to 3)))
      eventually(
        nodes.head.read(Newer.Earnings("all")).groupMapReduce(identity)(_ => 1)(_ + _),
        (quiet.map(_ -> 3) ++ members.map(_ -> 110) :+ ("new" -> 9)).toMap
      )
    }
  }

  test("an event that comes after a rebuild has folded those that another runtime holds is folded at once") {
    val shared       = newStore()
    val sender       = Runtime(First, shared).tap(_.close())
    val (slow, gate) = (shared.node(), new Gate)
    slow.before = {
      case Call.Finish(_)              => gate.pass()
      case Call.Take if slow.isHolding => gate.pass()
    }
    useRuntimes(Runtime.withLease(longLease)(First, slow)) {
      earn(sender, "ann", 1 to 1)
      gate.waitUntilReached()
      shared.endHour()
      useRuntimes(Runtime(First, shared.node())) {
        eventually(sender.read(Earnings("ann")), 1)
        earn(sender, "ann", 2 to 2)
        gate.open()
        eventually(sender.read(Earnings("ann")), 3)
      }
    }
  }

  test("an event that an older node saves just before a rebuild has folded the instance is folded at once") {
    val store   = newStore()
    val older   = Runtime(NoView, store.node()).tap(_.close())
    earn(older, "ann", 1 to 1)
    val isFirst = new AtomicBoolean(true)
    store.before = { case Call.Finish(_) if isFirst.getAndSet(false) => earn(older, "ann", 2 to 2) }
    val newer   = Runtime(First, store)
    useRuntimes(newer)(eventually(filled(newer.read(Earnings("ann"))), Some(3)))
  }

  test("a raised version of a view computes its values from the history, and finds later what a runtime of the older one saves meanwhile") {
    val store = newStore()
    val older = Runtime(First, store.node())
    useRuntimes(older) {
      earn(older, "ann", 1 to 3)
      eventually(older.read(Earnings("ann")), 6)
      val newer = Runtime(Newer.Model, store)
      useRuntimes(newer) {
        eventually(filled(newer.read(Newer.Earnings("ann"))), Some(earned(1 to 3)))
        assertEquals(older.read(Earnings("ann")), 6)
        earn(older, "ann", 4 to 4)
        earn(older, "bob", 1 to 1)
        store.endHour()
        eventually((newer.read(Newer.Earnings("ann")), newer.read(Newer.Earnings("bob"))), (earned(1 to 4), earned(1 to 1)))
      }
    }
  }

  test("a raised version of a view lists its keys in the same order and with the same event ids, even for events at the same time") {
    val (store, time) = (newStore(), new AtomicLong)
    val older         = Runtime.withClock(() => time.get)(Ledger, store.node())
    useRuntimes(older) {
      val members = List("red", "blue").flatMap(team => (1 to 3).map(n => s"$team/$n"))
      for (n <- 1 to 4) {
        time.set(n / 2L)
        members.foreach(earn(older, _, n to n))
      }
      eventually(older.read(Teams.oldest(10)).values.map(_(1)).sum, 60)
      eventually(older.read(Statement.oldest(100)).values.size, 24)
      val newer   = Runtime(NewerLedger.Model, store)
      useRuntimes(newer) {
        eventually(filled(newer.read(NewerLedger.Statement.oldest(100))), Some(older.read(Statement.oldest(100))))
        eventually(filled(newer.read(NewerLedger.Teams.newest(10))), Some(older.read(Teams.newest(10))))
      }
    }
  }

  test("a key goes back in the pages of a view when an earlier event changes it later") {
    val (store, time)                                                                                         = (newStore(), new AtomicLong)
    val runtime                                                                                               = Runtime.withClock(() => time.get)(Ledger, store)
    // Its events don't wake the views.
    val other                                                                                                 = Runtime.withClock(() => time.get)(NoView, store.node())
    def earnAt[W <: Subscriber](at: Long, runtime: Runtime[? <: Model[Points.type, W]], member: String): Unit = {
      time.set(at)
      earn(runtime, member, 1 to 1)
    }
    useRuntimes(runtime, other) {
      earnAt(-2, other, "red/ann")
      earnAt(-1, runtime, "blue/bob")
      earnAt(1, runtime, "red/cat")
      eventually(runtime.read(Teams.newest(10)), Page(Vector("red" -> 1, "blue" -> 1), None))
      earnAt(2, runtime, "red/ann")
      eventually(runtime.read(Teams.newest(10)), Page(Vector("blue" -> 1, "red" -> 3), None))
    }
  }
}

object RebuildSpec {
  val NoView = Model(Points)
  val First  = Model(Points)(Earnings)

  object EarnAll extends Transaction(Points) {
    case class Command(members: List[String], points: Int)

    type Error = Nothing
    type Reply = Unit

    def handle(command: Command) = command.members.foreach(member => Points(member).handle(Points.Command.Earn(command.points)): Unit)
  }

  object Newer {
    object Earnings extends View[String, List[String]] {
      override val version = 2

      def initial = Nil

      val on = from(Points) {
        case (member, Points.Event.Earned(points)) =>
          update(member)(_ :+ s"earned $points")
          update("all")(_ :+ member)
      }
    }
    val Model = puredomain.Model(Points)(Earnings)
  }

  object Statement extends View[(String, EventId), Int] {
    def initial = 0

    val on = from(Points) { case (member, Points.Event.Earned(points)) => update((member, eventId))(_ + points) }
  }

  object Teams extends View[String, Int] {
    def initial = 0

    val on = from(Points) { case (member, Points.Event.Earned(points)) => update(member.takeWhile(_ != '/'))(_ + points) }
  }

  val Ledger = Model(Points)(Statement, Teams)

  object NewerLedger {
    object Statement extends View[(String, EventId), Int] {
      override val version = 2
      def initial          = 0
      val on               = RebuildSpec.Statement.on
    }

    object Teams extends View[String, Int] {
      override val version = 2
      def initial          = 0
      val on               = RebuildSpec.Teams.on
    }

    val Model = puredomain.Model(Points)(Statement, Teams)
  }
}
