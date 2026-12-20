package app

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS

import fixtures.*

import crucible.{Model, Subscriber, View}
import crucible.runtime.*

/**
  * A view is filled from the history of the event-sourced aggregates that it reads, when it is new or when its version is raised.
  */
abstract class RebuildSpec extends RuntimeSuite {
  import Points.Command.Earn
  import RebuildSpec.*
  import WatchedStore.Call

  // What `read` returns, once the view is filled.
  private def filled[A](read: => A): Option[A] =
    try Some(read)
    catch { case RebuildInProgress(_) => None }

  private def earn[W <: Subscriber](runtime: Runtime[? <: Model[Points.type, W]], member: String, points: Range): Unit =
    points.foreach(n => runtime.send(Points(member, Earn(n))): Unit)

  private def earned(points: Range): List[String] = points.map(n => s"earned $n").toList

  test("a view that is added to a model is filled from the history, and can't be read before") {
    val (store, gate) = (newStore(), new Gate)
    val before        = Runtime(NoView, store.node())
    earn(before, "ann", 1 to 120)
    earn(before, "bob", 1 to 3)
    store.before = { case Call.Take => gate.pass() }
    val after         = Runtime(First, store)
    useRuntimes(before, after) {
      assertEquals(intercept[RebuildInProgress](after.read(Earnings("ann"))).view, "Earnings")
      gate.open()
      eventually(filled(after.read(Earnings("ann"))), Some((1 to 120).sum))
      assertEquals(after.read(Earnings("bob")), 6)
      earn(after, "bob", 4 to 4)
      eventually(after.read(Earnings("bob")), 10)
    }
  }

  test("a rebuild that a runtime leaves in the middle goes on in another one, and folds each event once") {
    val store   = newStore()
    val before  = Runtime(NoView, store)
    before.close()
    val members = (1 to 5).map(n => s"member $n")
    members.foreach(earn(before, _, 1 to 5))
    val (a, b)  = (store.node(), store.node())
    val stuck   = new CountDownLatch(1)
    // The first instances are folded, and what completes the last of them fails.
    def folds   = a.calls { case Call.Finish(_) => }
    a.before = {
      case Call.Directory if folds >= 4 =>
        stuck.countDown()
        throw new IOException("crash")
    }
    useRuntimes(Runtime(Newer.Model, a))(assert(stuck.await(10, SECONDS)))
    a.endLeases()
    val after   = Runtime(Newer.Model, b)
    useRuntimes(after) {
      eventually(members.map(member => filled(after.read(Newer.Earnings(member)))).distinct, List(Some(earned(1 to 5))))
    }
  }

  test("commands that are sent during a rebuild are folded once, in order") {
    val store   = newStore()
    val before  = Runtime(NoView, store)
    before.close()
    val members = (1 to 3).map(n => s"member $n").toList
    val quiet   = members.map(member => s"quiet $member")
    quiet.zip(members).foreach { (one, other) =>
      earn(before, one, 1 to 20)
      earn(before, other, 1 to 120)
    }
    val stores  = List.fill(4)(store.node())
    // The rebuild starts with the commands.
    val gate    = new Gate
    stores.foreach(_.before = { case Call.Take => gate.pass() })
    val nodes   = stores.map(Runtime(Newer.Model, _))
    useRuntimes(nodes*) {
      val sends = (members :+ "new").zip(nodes).map((member, node) => () => earn(node, member, 121 to 150))
      runTogether(sends :+ (() => gate.open())): Unit
      eventually(members.map(member => filled(nodes.head.read(Newer.Earnings(member)))).distinct, List(Some(earned(1 to 150))))
      eventually(nodes.head.read(Newer.Earnings("new")), earned(121 to 150))
      // Only the rebuild folds these, and it changes the same key as the others.
      assertEquals(quiet.map(member => nodes.head.read(Newer.Earnings(member))).distinct, List(earned(1 to 20)))
      eventually(
        nodes.head.read(Newer.Earnings("all")).groupMapReduce(identity)(_ => 1)(_ + _),
        (quiet.map(_ -> 20) ++ members.map(_ -> 150) :+ ("new" -> 30)).toMap
      )
    }
  }

  test("an event that comes after a rebuild has folded those that another runtime holds is folded at once") {
    val shared       = newStore()
    val sender       = Runtime(First, shared)
    sender.close()
    val (slow, gate) = (shared.node(), new Gate)
    slow.before = { case Call.Finish(_) => gate.pass() }
    useRuntimes(Runtime(First, slow)) {
      earn(sender, "ann", 1 to 1)
      gate.waitUntilReached()
      shared.endHour()
      useRuntimes(Runtime(First, shared.node())) {
        eventually(sender.read(Earnings("ann")), 1)
        earn(sender, "ann", 2 to 2)
        gate.open()
        // Before the end of the lease of the one that is late.
        eventually(sender.read(Earnings("ann")), 3)
      }
    }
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
}

object RebuildSpec {
  val NoView = Model(Points)
  val First  = Model(Points)(Earnings)

  /**
    * A version of `Earnings` that keeps each change, and who earned points in one more key.
    */
  object Newer {
    object Earnings extends View[String, List[String]] {
      override val version = 2

      def initial = Nil

      val on = from(Points) {
        case (member, Points.Event.Earned(points)) =>
          at(member)(_ :+ s"earned $points")
          at("all")(_ :+ member)
      }
    }
    val Model = crucible.Model(Points)(Earnings)
  }
}
