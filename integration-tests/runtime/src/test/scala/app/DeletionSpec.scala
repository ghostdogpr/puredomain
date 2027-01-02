package app

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.duration.*
import scala.util.chaining.*

import fixtures.*

import puredomain.Page
import puredomain.runtime.*

abstract class DeletionSpec extends RuntimeSuite {
  import Points.Command.{Earn, Spend}
  import RebuildSpec.{First, NoView}
  import WatchedStore.Call

  private val alice = AccountId("alice")

  // With the runtime closed and the views caught up, the next write must be the deletion.
  private def beforeNextDeletion(node: WatchedStore)(work: => Unit): Unit = {
    val isFirst = new AtomicBoolean(true)
    node.before = { case Call.Write | Call.Finish(_) if isFirst.getAndSet(false) => work }
  }

  test("a runtime that has the old state of a deleted instance in its cache starts from the initial one") {
    val store                                          = newStore()
    val (bank, others)                                 = (Runtime(Bank, store), List.fill(3)(Runtime(Bank, store.node())))
    def deposit(bank: Runtime[Bank.type], amount: Int) = Abort(bank.send(Account(alice, Account.Command.Deposit(amount))))
    useRuntimes((bank :: others)*) {
      deposit(bank, 10): Unit
      others.foreach(other => assertEquals(other.query(Account.balance(alice)), 10))
      bank.delete(Account, alice)
      assertEquals(others(0).query(Account.balance(alice)), 0)
      assertEquals(Abort(others(1).send(Account(alice, Account.Command.Withdraw(5)))), Left(Account.Insufficient(alice, 0)))
      assertEquals(deposit(others(2), 1), Right(1))
      assertEquals(deposit(bank, 1), Right(2))
    }
  }

  test("an instance that is deleted while a page is read isn't on it, and the next page still follows") {
    val store = newStore()
    val bank  = Runtime.withClock(nextTick)(Bank, store)
    val other = Runtime(Bank, store.node())
    val bob   = AccountId("bob")
    useRuntimes(bank, other) {
      List(alice, bob).foreach(id => Abort(bank.send(Account(id, Account.Command.Deposit(1)))): Unit)
      val isFirst = new AtomicBoolean(true)
      store.before = { case Call.Get if isFirst.getAndSet(false) => other.delete(Account, alice) }
      val page    = bank.query(Account.all.oldest(1))
      assertEquals(page.values, Vector.empty)
      assertEquals(bank.query(Account.all.oldest(1, after = page.next)), Page(Vector(bob -> 1), None))
    }
  }

  test("a deleted history starts again from the initial state in every runtime, even when the new one is shorter than the old one") {
    val store                                             = newStore()
    val nodes                                             = List.fill(4)(Runtime(NoView, store.node()))
    val (loyalty, others)                                 = (nodes.head, nodes.tail)
    def earn(loyalty: Runtime[NoView.type], points: Int)  = loyalty.send(Points("ann", Earn(points)))
    def spend(loyalty: Runtime[NoView.type], points: Int) = Abort(loyalty.send(Points("ann", Spend(points))))
    useRuntimes(nodes*) {
      (1 to 3).foreach(_ => earn(loyalty, 10): Unit)
      others.init.foreach(other => assertEquals(spend(other, 50), Left(Points.NotEnough(30))))
      earn(loyalty, 10): Unit
      loyalty.delete(Points, "ann")
      (1 to 2).foreach(_ => earn(loyalty, 1): Unit)
      assertEquals(spend(others(0), 5), Left(Points.NotEnough(2)))
      assertEquals(others.map(earn(_, 1)), List(3, 4, 5))
      others(0).delete(Points, "ann")
      assertEquals(nodes.map(earn(_, 1)), List(1, 2, 3, 4))
    }
  }

  test("a deletion leaves neither the state, the history nor the outcomes of an instance in the store, nor its events and scheduled commands") {
    val (states, histories, alarms) = (newStore(), newStore(), newStore())
    val bonuses                     = Runtime(Bonuses, states).tap(_.close())
    val loyalty                     = Runtime(NoView, histories).tap(_.close())
    val clock                       = Runtime(Alarms, alarms).tap(_.close())
    def traces                      = List(states, histories, alarms).map(_.texts.count(text => text.contains("carl") || text.contains("Earn")))
    Abort(bonuses.send(Referral("ann", Referral.Command.Refer(List("carl"))), id = "1")): Unit
    Abort(loyalty.send(Points("ann", Earn(1)), id = "1")): Unit
    clock.send(Alarm("tea", Alarm.Command.Set(early = false)), "carl")
    // The state, the event for the policy and the outcome, then the history and the outcome, then the scheduled command.
    assertEquals(traces, List(3, 2, 1))
    bonuses.delete(Referral, "ann")
    loyalty.delete(Points, "ann")
    clock.delete(Alarm, "tea")
    assertEquals(traces, List(0, 0, 0))
    assertEquals(bonuses.lag(Bonus), 0.seconds)
  }

  test("the views have handled the last events of an instance once it is deleted") {
    val loyalty = Runtime(Loyalty, newStore()).tap(_.close())
    // More than a view handles at once.
    (1 to 101).foreach(_ => loyalty.send(Points("ann", Earn(1))): Unit)
    assertEquals(loyalty.read(Earnings("ann")), 0)
    loyalty.delete(Points, "ann")
    assertEquals(loyalty.read(Earnings("ann")), 101)
  }

  test("the views have handled the last events once the instance is deleted, even if another runtime stops in the middle of them") {
    val store         = newStore()
    val loyalty       = Runtime(Loyalty, store).tap(_.close())
    val (other, node) = (store.node(), store.node())
    // It is closed before there is any work, or it could keep the lease of the view.
    val deleting      = Runtime(Loyalty, node).tap(_.close())
    (1 to 101).foreach(n => Abort(loyalty.send(Referral("ann", Referral.Command.Refer(List(s"friend $n"))))): Unit)
    // The other runtime only handles the first part, after the deletion has read how far the view is.
    other.before = { case Call.Take if other.claims > 0 => throw new IOException("crash") }
    val isFirst       = new AtomicBoolean(true)
    node.before = {
      case Call.Read if isFirst.getAndSet(false) =>
        useRuntimes(Runtime(Loyalty, other))(eventually(loyalty.read(Activity("ann")).size, 100))
    }
    deleting.delete(Referral, "ann")
    assertEquals(loyalty.read(Activity("ann")).size, 101)
  }

  test("an instance whose last events a view can't handle isn't deleted") {
    val faulty = Runtime(Faulty, newStore()).tap(_.close())
    faulty.send(Fault("bad", Fault.Command.Divide(4))): Unit
    intercept[IllegalStateException](faulty.delete(Fault, "bad")): Unit
    assertEquals(faulty.send(Fault("bad", Fault.Command.Average)), 25)
  }

  test("a deletion that conflicts with a command of another runtime starts again, with the events and the scheduled commands of this one") {
    val store           = newStore()
    val (node, clock)   = (store.node(), store.node())
    val (first, a)      = (Runtime(First, store).tap(_.close()), Runtime(First, node).tap(_.close()))
    beforeNextDeletion(node)(first.send(Points("ann", Earn(5))): Unit)
    a.delete(Points, "ann")
    assertEquals(first.read(Earnings("ann")), 5)
    assertEquals(first.send(Points("ann", Earn(1))), 1)
    val (alarms, b)     = (Runtime(Alarms, store.node()).tap(_.close()), Runtime(Alarms, clock).tap(_.close()))
    def set(by: String) = alarms.send(Alarm("tea", Alarm.Command.Set(early = false)), by)
    beforeNextDeletion(clock)(set("ann"))
    b.delete(Alarm, "tea")
    set("bob")
    useRuntimes(Runtime(Alarms, store.node()))(eventually(alarms.read(Rings("tea")), List("bob")))
  }

  test("an instance with a long id that isn't ASCII works like the others, and starts again once it is deleted") {
    val id                = "日本 \"é\"\n" * 200
    val (loyalty, alarms) = (Runtime(Loyalty, newStore()), Runtime(Alarms, newStore()))
    useRuntimes(loyalty, alarms) {
      List(id, s"$id 2").foreach(member => loyalty.send(Points(member, Earn(5)), id = id): Unit)
      eventually(loyalty.read(Earnings.oldest(2)).values, Vector(id -> 5, s"$id 2" -> 5))
      assertEquals(loyalty.read(Earnings(id)), 5)
      alarms.send(Alarm(id, Alarm.Command.Set(early = false)), "ann")
      eventually(alarms.read(Rings(id)), List("ann"))
      loyalty.delete(Points, id)
      List(6, 6).foreach(total => assertEquals(loyalty.send(Points(id, Earn(6)), id = id), total))
      assertEquals(loyalty.send(Points(s"$id 2", Earn(5)), id = id), 5)
      eventually(loyalty.read(Earnings(id)), 11)
    }
  }

  test("a view that is added after a deletion gets the new events, also those that only its second pass finds") {
    val store             = newStore()
    val older             = Runtime(NoView, store.node()).tap(_.close())
    def earn(points: Int) = older.send(Points("ann", Earn(points))): Unit
    List(1, 2, 3).foreach(earn)
    older.delete(Points, "ann")
    List(10, 20).foreach(earn)
    older.delete(Points, "bob")
    older.send(Points("bob", Earn(5))): Unit
    val newer             = Runtime(First, store)
    useRuntimes(newer) {
      eventually(scala.util.Try(newer.read(Earnings("ann"))).toOption, Some(30))
      assertEquals(newer.read(Earnings("bob")), 5)
      List(100, 200).foreach(earn)
      // The older runtime doesn't know the view, which doesn't get these events.
      older.delete(Points, "ann")
      earn(1000)
      store.endHour()
      eventually(newer.read(Earnings("ann")), 1030)
      newer.send(Points("ann", Earn(1))): Unit
      eventually(newer.read(Earnings("ann")), 1031)
    }
  }
}
