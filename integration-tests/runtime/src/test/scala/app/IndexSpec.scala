package app

import java.util.concurrent.TimeUnit.SECONDS

import scala.util.chaining.*

import puredomain.*
import puredomain.runtime.*

abstract class IndexSpec extends RuntimeSuite {
  import IndexSpec.{Newer, Older, Raised}
  import IndexSpec.Change.{Order, Pay}
  import WatchedStore.Call

  private def openOlder(store: WatchedStore) = Runtime.withClock(nextTick)(Older.Restaurant, store).tap(_.close())
  private def openNewer(store: WatchedStore) = Runtime.withClock(nextTick)(Newer.Restaurant, store)

  private def payOlder(node: Runtime[Older.Restaurant.type], guest: String, amount: Int): Unit = node.send(Older.Bill(guest, Pay(amount)))
  private def payNewer(node: Runtime[Newer.Restaurant.type], guest: String, amount: Int): Unit = node.send(Newer.Bill(guest, Pay(amount)))

  private def guestsOf(node: Runtime[Newer.Restaurant.type], paid: Int): List[String] =
    node.query(Newer.Bill.ofPaid(paid).oldest(10)).values.map(_(0)).toList

  test("a command changes the lists of all nodes at once, and only writes the rows of the keys that it changes") {
    val store         = newStore()
    val (node, other) = (openNewer(store).tap(_.close()), openNewer(store.node()).tap(_.close()))
    val changes       = List[(() => Unit, Int)](
      (() => payNewer(node, "ann", 0))                  -> 0,
      (() => payNewer(node, "ann", 1))                  -> 1,
      (() => node.send(Newer.Bill("ann", Order)): Unit) -> 0,
      (() => payNewer(node, "ann", 1))                  -> 2,
      (() => payNewer(node, "ann", -2))                 -> 1,
      (() => payNewer(node, "ann", 3))                  -> 1,
      (() => node.delete(Newer.Bill, "ann"))            -> 1
    )
    val lists         = changes.map { (change, rows) =>
      change()
      val keys = store.keysOfWrites.last
      assertEquals(keys.count(WatchedStore.isOf(_, "index")), rows)
      assert(!keys.exists(WatchedStore.isOf(_, "delivery")))
      (1 to 3).filter(guestsOf(other, _).nonEmpty).toList
    }
    assertEquals(lists, List(Nil, List(1), List(1), List(2), Nil, List(3), Nil))
  }

  test("a list that is added to an aggregate gets its instances in the order of their first saves, and can't be read before") {
    val store = newStore()
    val older = openOlder(store.node())
    List("cat" -> 1, "ann" -> 1, "bob" -> 2, "dan" -> 0).foreach(payOlder(older, _, _))
    val gate  = new Gate
    store.before = { case Call.Take => gate.pass() }
    val newer = openNewer(store)
    useRuntimes(newer) {
      assertEquals(intercept[RebuildInProgress](guestsOf(newer, 1)).name, "Bill.ofPaid")
      payNewer(newer, "eve", 1)
      payNewer(newer, "bob", -1)
      gate.open()
      eventually(filled(guestsOf(newer, 1)), Some(List("cat", "ann", "bob", "eve")))
      assertEquals(guestsOf(newer, 2), Nil)
    }
  }

  test("a raised version of a list is filled with its new keys") {
    val store = newStore()
    val newer = openNewer(store.node()).tap(_.close())
    payNewer(newer, "ann", 2)
    val node  = Runtime(Raised.Restaurant, store)
    def lists = List("1", "2", "3").map(paid => node.query(Raised.Bill.ofPaid(paid).oldest(10)).values.map(_(1)))
    useRuntimes(node) {
      eventually(filled(lists), Some(List(Vector(2), Vector(2), Vector())))
      payNewer(newer, "ann", 1)
      eventually(lists, List(Vector(3), Vector(3), Vector(3)))
      node.send(Raised.Bill("ann", Pay(-2)))
      assertEquals(lists, List(Vector(1), Vector(), Vector()))
    }
  }

  test("what a node that doesn't know the list does is listed shortly after, and the rows that it leaves behind are never shown") {
    val store = newStore()
    val older = openOlder(store.node())
    List("ann", "bob").foreach(payOlder(older, _, 1))
    val newer = openNewer(store)
    useRuntimes(newer) {
      eventually(filled(guestsOf(newer, 1)), Some(List("ann", "bob")))
      payOlder(older, "ann", 1)
      payOlder(older, "cat", 2)
      eventually(guestsOf(newer, 2), List("ann", "cat"))
      assertEquals(guestsOf(newer, 1), List("bob"))
      older.delete(Older.Bill, "bob")
      assertEquals(guestsOf(newer, 1), Nil)
      payNewer(newer, "bob", 1)
      assertEquals(guestsOf(newer, 1), List("bob"))
    }
  }

  test("an instance whose first write was in flight when the list was added is listed an hour later") {
    val store        = newStore()
    val (late, gate) = (store.node(), new Gate)
    val sender       = openOlder(late)
    payOlder(openOlder(store.node()), "ann", 1)
    late.before = { case Call.Write => gate.pass() }
    val write        = start(payOlder(sender, "bob", 1)).result
    gate.waitUntilReached()
    val newer        = openNewer(store)
    useRuntimes(newer) {
      eventually(filled(guestsOf(newer, 1)), Some(List("ann")))
      gate.open()
      write.get(10, SECONDS)
      assertEquals(guestsOf(newer, 1), List("ann"))
      store.endHour()
      eventually(guestsOf(newer, 1).toSet, Set("ann", "bob"))
    }
  }
}

object IndexSpec {
  abstract class Bills extends Aggregate[String, Unit] {
    type State           = Bill.State
    type Command[+E, +A] = Change[E, A]

    def initial: State = Bill.initial

    def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
      case Change.Order       => update(_.order)
      case Change.Pay(amount) => update(_.pay(amount))
    }
  }

  enum Change[+E, +A] {
    case Order            extends Change[Nothing, Unit]
    case Pay(amount: Int) extends Change[Nothing, Unit]
  }

  abstract class ListedBills extends Bills {
    val ofPaid = queryAllBy(Option.when(state.paid > 0)(state.paid))(state.paid)
  }

  object Older {
    object Bill extends Bills
    val Restaurant = Model(Bill)
  }

  object Newer {
    object Bill extends ListedBills
    val Restaurant = Model(Bill)
  }

  object Raised {
    object Bill extends Bills {
      val ofPaid = queryAllBy((1 to state.paid).map(_.toString), version = 2)(state.paid)
    }
    val Restaurant = Model(Bill)
  }
}
