package app

import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

import fixtures.*
import fixtures.Account.{Command, Insufficient}

import puredomain.{Model, Transaction}
import puredomain.runtime.*

abstract class TransactionsSpec extends RuntimeSuite {
  import WatchedStore.Call

  private val (alice, bob, carol, dave) = (AccountId("alice"), AccountId("bob"), AccountId("carol"), AccountId("dave"))

  // Runs each action of `actions` before the store of `store` is asked for a value for the time that it has as a key.
  private def beforeGets(store: WatchedStore)(actions: Map[Int, () => Any]): AtomicInteger = {
    val gets = new AtomicInteger
    store.before = { case Call.Get => actions.get(gets.incrementAndGet()).foreach(_()) }
    gets
  }

  test("transactions that take the same accounts in different orders, in two runtimes, all end, and none sees a part of another") {
    val store    = newStore()
    val nodes    = List.fill(2)(Runtime(Banks, store.node()))
    val accounts = List(alice, bob, carol)
    useRuntimes(nodes*) {
      Abort(nodes.head.send(Share(100, accounts))): Unit
      val totals = runTogether(List.tabulate(240) { n => () =>
        val bank = nodes(n % 2)
        val from = n / 2 % 3
        if (n % 5 == 0) bank.send(Total(accounts))
        else {
          Abort(bank.send(Transfer(accounts(from), accounts((from + 1 + n / 6 % 2) % 3), 1 + n % 7))): Unit
          300
        }
      })
      assertEquals(totals.toSet, Set(300))
      nodes.foreach(bank => assertEquals(bank.send(Total(accounts)), 300))
    }
  }

  test("transactions of many clients of one runtime that share an account are each decided once with it") {
    val store = newStore()
    val bank  = Runtime(Banks, store)
    useRuntimes(bank) {
      val balances = runTogether(List.tabulate(50)(n => () => Abort(bank.send(Share(1, List(AccountId(s"client $n"), alice)))).map(_.last)))
      assertEquals(balances.flatMap(_.toOption).sorted, (1 to 50).toList)
      assertEquals(store.calls { case Call.Write => }, 50)
    }
  }

  test("a transaction reads each instance once, before it waits for its turns") {
    val store = newStore()
    val bank  = Runtime(Banks, store)
    useRuntimes(bank) {
      assertEquals(Abort(bank.send(Share(1, List(alice, bob)))), Right(List(1, 1)))
      assertEquals(store.calls { case Call.Get => }, 2)
    }
  }

  test("a transaction that changes nothing doesn't wait for those that use its instances") {
    val (store, gate) = (newStore(), new Gate)
    val bank          = Runtime(Banks, store)
    useRuntimes(bank) {
      Abort(bank.send(Share(1, List(alice, bob)))): Unit
      store.before = { case Call.Write if !gate.isReached => gate.pass() }
      val share = start(Abort(bank.send(Share(1, List(alice, bob))))).result
      gate.waitUntilReached()
      assertEquals(start(Abort(bank.send(Transfer(alice, bob, 9)))).result.get(10, SECONDS), Left(Insufficient(alice, 1)))
      assertEquals(start(bank.send(Total(List(alice, bob)))).result.get(10, SECONDS), 2)
      gate.open()
      assertEquals(share.get(10, SECONDS), Right(List(2, 2)))
    }
  }

  test("a transaction waits for those that came before it to its instances, and not for those to others or that came after it") {
    val (store, gate) = (newStore(), new Gate)
    val bank          = Runtime(Banks, store)
    useRuntimes(bank) {
      // The runtime then has them all, so that a thread only parks to wait for its turn.
      Abort(bank.send(Share(1, List(alice, bob, carol, dave)))): Unit
      store.before = { case Call.Write if !gate.isReached => gate.pass() }
      val first  = start(Abort(bank.send(Share(1, List(alice, bob))))).result
      gate.waitUntilReached()
      assertEquals(Abort(bank.send(Share(1, List(carol, dave)))), Right(List(2, 2)))
      val second = start(Abort(bank.send(Follow(bob, 1, dave, carol))))
      waitUntilParked(second.thread)
      val third  = start(Abort(bank.send(Account(bob, Command.Deposit(100)))))
      waitUntilParked(third.thread)
      gate.open()
      assertEquals(first.get(10, SECONDS), Right(List(2, 2)))
      assertEquals(second.result.get(10, SECONDS), Right(12))
      assertEquals(third.result.get(10, SECONDS), Right(112))
      // None of them was decided again after a conflict.
      assertEquals(store.calls { case Call.Write => }, 5)
    }
  }

  test("a transaction that waits for an instance only holds back the scheduled commands of those that it uses") {
    val (store, gate) = (newStore(), new Gate)
    val (alarms, own) = (Runtime(AlarmPairs, store), Runtime(AlarmPairs, store.node()))
    val set           = Alarm.Command.Set(early = false, after = puredomain.hours(1))
    own.close()
    store.before = { case Call.Write if !gate.isReached => gate.pass() }
    useRuntimes(alarms) {
      val first = start(alarms.send(Alarm("b", set), "ann")).result
      gate.waitUntilReached()
      val both  = start(alarms.send(BothAlarms("b", "a", "bob")))
      waitUntilParked(both.thread)
      List("a", "c").foreach(id => own.send(Alarm(id, Alarm.Command.Set(early = false)), "ann"))
      eventually(alarms.read(Rings("c")), List("ann"))
      assertEquals(alarms.read(Rings("a")), Nil)
      assert(!both.result.isDone)
      gate.open()
      first.get(10, SECONDS)
      both.result.get(10, SECONDS)
      eventually(alarms.read(Rings("a")), List("ann"))
    }
  }

  test("two transactions that read what the other one changes, and that two runtimes decide at the same time, aren't both applied") {
    val store  = newStore()
    val stores = List.fill(2)(store.node())
    val banks  = stores.map(Runtime(Banks, _))
    useRuntimes(banks*) {
      Abort(banks.head.send(Share(5, List(alice, bob)))): Unit
      meetBeforeNextWrite(stores)
      val withdrawals = List((alice, bob), (bob, alice)).map(Spare(_, _))
      assertEquals(runTogether(banks.zip(withdrawals).map((bank, one) => () => Abort(bank.send(one)))).count(_.isRight), 1)
      banks.foreach(bank => assertEquals(bank.send(Total(List(alice, bob))), 5))
    }
  }

  test("transactions that two runtimes decide at the same time on the same histories are each applied once") {
    val store  = newStore()
    val stores = List.fill(2)(store.node())
    val nodes  = stores.map(Runtime(Gifts, _))
    useRuntimes(nodes*) {
      List("ann", "bob").foreach(member => nodes.head.send(Points(member, Points.Command.Earn(100))))
      meetBeforeNextWrite(stores)
      val gifts = List.fill(10)(nodes).flatten.map(node => () => Abort(node.send(Give("ann", "bob"))))
      assertEquals(runTogether(gifts).flatMap(_.toOption).sorted, (80 to 99).toList)
      assertEquals(nodes.map(_.send(Points("bob", Points.Command.Earn(0)))), List(120, 120))
    }
  }

  test("a rejection and a reply never come from states that another runtime changed since") {
    val store  = newStore()
    val (a, b) = (Runtime(Banks, store.node()), Runtime(Banks, store.node()))
    useRuntimes(a, b) {
      Abort(a.send(Share(10, List(alice, bob)))): Unit
      Abort(b.send(Transfer(alice, bob, 10))): Unit
      assertEquals(Abort(a.send(Transfer(alice, bob, 5))), Left(Insufficient(alice, 0)))
      Abort(b.send(Transfer(bob, alice, 20))): Unit
      assertEquals(Abort(a.send(Transfer(alice, bob, 15))), Right(5))
      assertEquals(Abort(b.send(Transfer(alice, bob, 6))), Left(Insufficient(alice, 5)))
      Abort(b.send(Transfer(bob, alice, 1))): Unit
      assertEquals(a.send(Total(List(alice, bob))), 20)
    }
  }

  test("a reply never comes from states that another runtime changed while they were read") {
    val store         = newStore()
    val (bank, other) = (Runtime(Banks, store), Runtime(Banks, store.node()))
    useRuntimes(bank, other) {
      Abort(other.send(Share(10, List(alice, bob)))): Unit
      // Between the two accounts, when it reads them for the first time and then again.
      val gets = beforeGets(store)(List(2, 6).map(_ -> (() => Abort(other.send(Transfer(alice, bob, 5))))).toMap)
      assertEquals(bank.send(Total(List(alice, bob))), 20)
      assertEquals(gets.get, 10)
    }
  }

  test("a transaction that throws saves nothing, and is decided again if another runtime changed one of its states since") {
    val store           = newStore()
    val (faulty, other) = (Runtime(Averages, store), Runtime(Averages, store.node()))
    useRuntimes(faulty, other) {
      intercept[ArithmeticException](faulty.send(DivideByAverage("b", "a"))): Unit
      assertEquals(store.calls { case Call.Write => }, 0)
      // After it has read both.
      beforeGets(store)(Map(3 -> (() => other.send(Fault("a", Fault.Command.Divide(1)))))): Unit
      assertEquals(faulty.send(DivideByAverage("b", "a")), 100)
    }
  }

  test("a transaction finds other instances when it is decided again") {
    val store         = newStore()
    val (bank, other) = (Runtime(Banks, store), Runtime(Banks, store.node()))
    useRuntimes(bank, other) {
      store.before = { case Call.Write => store.before = PartialFunction.empty; Abort(other.send(Share(1, List(bob)))): Unit }
      // `bob` has nothing at first.
      assertEquals(Abort(bank.send(Follow(bob, 0, dave, carol))), Right(10))
      assertEquals(List(bob, carol, dave).map(account => bank.send(Total(List(account)))), List(11, 10, 0))
    }
  }

  test("a transaction that catches a failure of the store or of a codec saves nothing") {
    val store = newStore()
    val bank  = Runtime(Banks, store)
    useRuntimes(bank) {
      // The runtime then has the first account, so only the failure that the transaction catches is left.
      Abort(bank.send(Account(bob, Command.Deposit(1)))): Unit
      store.before = { case Call.Get => throw new IOException("connection refused") }
      intercept[StoreFailure](Abort(bank.send(Careless(bob, alice)))): Unit
      store.before = PartialFunction.empty
      intercept[CodecFailure](Abort(bank.send(Careless(bob, AccountId("\ud83d"))))): Unit
      assertEquals(store.calls { case Call.Write => }, 1)
    }
  }

  test("a transaction that is interrupted while it reads its instances for the first time isn't applied") {
    val (store, gate) = (newStore(), new Gate)
    val bank          = Runtime(Banks, store)
    store.before = { case Call.Get if !gate.isReached => gate.pass() }
    useRuntimes(bank) {
      val share = start(Abort(bank.send(Share(1, List(alice, bob)))))
      gate.waitUntilReached()
      share.thread.interrupt()
      assert(intercept[ExecutionException](share.result.get(10, SECONDS)).getCause.isInstanceOf[InterruptedException])
      assertEquals(store.calls { case Call.Write => }, 0)
    }
  }

  test("a transaction that an interrupted thread sends isn't decided, even if it is rejected") {
    val store = newStore()
    val bank  = Runtime(Banks, store)
    useRuntimes(bank) {
      val transfer = start {
        Thread.currentThread.interrupt()
        Abort(bank.send(Transfer(alice, bob, 5), id = "1"))
      }
      assert(intercept[ExecutionException](transfer.result.get(10, SECONDS)).getCause.isInstanceOf[InterruptedException])
      assertEquals(store.calls { case Call.Get | Call.Write => }, 0)
    }
  }

  test("a transaction that two runtimes send with the same id is applied once") {
    val store = newStore()
    val nodes = List.fill(2)(Runtime(Banks, store.node()))
    useRuntimes(nodes*) {
      Abort(nodes.head.send(Share(10, List(alice)))): Unit
      val sends = List.fill(10)(nodes).flatten.map(node => () => Abort(node.send(Transfer(alice, bob, 4), id = "1")))
      assertEquals(runTogether(sends).toList, List.fill(20)(Right(6)))
      assertEquals(nodes.head.send(Total(List(bob))), 4)
    }
  }

  test("a transaction can have thousands of instances") {
    val bank     = Runtime(Banks, newStore())
    val accounts = List.tabulate(3000)(n => AccountId(s"client $n"))
    useRuntimes(bank)(assertEquals(Abort(bank.send(Share(1, accounts))).map(_.sum), Right(3000)))
  }
}

// Deposits in `account`, and then in `first` if its balance was `expected`, or else in `second`.
object Follow extends Transaction(Account) {
  case class Command(account: AccountId, expected: Int, first: AccountId, second: AccountId)

  type Error = Account.Closed.type
  type Reply = Int

  def handle(command: Command) = {
    val account = Account(command.account)
    val other   = Account(if (account.state.balance == command.expected) command.first else command.second)
    account.handle(Account.Command.Deposit(10)): Unit
    other.handle(Account.Command.Deposit(10))
  }
}

// Withdraws 5, and leaves at least 5 on the two accounts.
object Spare extends Transaction(Account) {
  case class Command(from: AccountId, other: AccountId)

  type Error = String | Insufficient | Account.Closed.type
  type Reply = Int

  def handle(command: Command) = {
    val from = Account(command.from)
    ensure(from.state.balance + Account(command.other).state.balance >= 10, "not enough")
    from.handle(Account.Command.Withdraw(5))
  }
}

object Careless extends Transaction(Account) {
  case class Command(first: AccountId, second: AccountId)

  type Error = Account.Closed.type
  type Reply = Unit

  def handle(command: Command) = {
    Account(command.first).handle(Account.Command.Deposit(1)): Unit
    try Account(command.second).handle(Account.Command.Deposit(1)): Unit
    catch { case _: Exception => () }
  }
}

val Banks = Model(Account, Transfer, Share, Total, Follow, Spare, Careless)

object Give extends Transaction(Points) {
  case class Command(from: String, to: String)

  type Error = Points.NotEnough
  type Reply = Int

  def handle(command: Command) = {
    Points(command.to).handle(Points.Command.Earn(1)): Unit
    Points(command.from).handle(Points.Command.Spend(1))
  }
}

val Gifts = Model(Points, Give)

object DivideByAverage extends Transaction(Fault) {
  case class Command(id: String, of: String)

  type Error = Nothing
  type Reply = Int

  def handle(command: Command) = {
    Fault(command.id).handle(Fault.Command.Divide(1)): Unit
    Fault(command.of).handle(Fault.Command.Average)
  }
}

val Averages = Model(Fault, DivideByAverage)

// Sets two alarms that ring after an hour.
object BothAlarms extends Transaction(Alarm) {
  case class Command(first: String, second: String, by: String)

  type Error = Nothing
  type Reply = Unit

  def handle(command: Command) =
    for (id <- List(command.first, command.second))
      Alarm(id).handle(Alarm.Command.Set(early = false, after = puredomain.hours(1)), command.by)
}

val AlarmPairs = Model(Alarm, BothAlarms)(Rings)
