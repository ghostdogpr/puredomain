package app

import java.util.concurrent.{ExecutionException, FutureTask}
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}

import scala.util.chaining.*

import fixtures.*
import fixtures.Account.Command

import puredomain.Page
import puredomain.runtime.*

abstract class ConcurrencySpec extends RuntimeSuite {
  import WatchedStore.Call

  private val alice = AccountId("alice")

  private def deposit(bank: Runtime[Bank.type], amount: Int): Int =
    Abort(bank.send(Account(alice, Command.Deposit(amount)))).fold(r => fail(s"rejected: $r"), identity)

  private def testQueue(name: String)(body: (WatchedStore, Runtime[Bank.type], Gate) => Unit): Unit = test(name) {
    val (store, gate) = (newStore(), new Gate)
    val bank          = Runtime(Bank, store)
    store.before = { case Call.Write if !gate.isReached => gate.pass() }
    useRuntimes(bank) {
      val first = start(deposit(bank, 1)).result
      gate.waitUntilReached()
      body(store, bank, gate)
      assertEquals(first.get(10, SECONDS), 1)
    }
  }

  private def queue(bank: Runtime[Bank.type], amount: Int): (thread: Thread, balance: FutureTask[Int]) = {
    val (thread, balance) = start(deposit(bank, amount))
    waitUntilParked(thread)
    (thread, balance)
  }

  testQueue("a command waits for those that came before it to its instance, and not for those of others") { (store, bank, gate) =>
    val balances = List(10, 20, 40).map(queue(bank, _).balance)
    assertEquals(Abort(bank.send(Account(AccountId("bob"), Command.Deposit(5)))), Right(5))
    assertEquals(bank.query(Account.balance(alice)), 0)
    gate.open()
    assertEquals(balances.map(_.get(10, SECONDS)), List(11, 31, 71))
    assertEquals(store.calls { case Call.Write => }, 5)
  }

  testQueue("a command that is interrupted while it waits isn't applied, and the next one still waits for its turn") { (store, bank, gate) =>
    val (second, third) = (queue(bank, 10), queue(bank, 100))
    second.thread.interrupt()
    assert(intercept[ExecutionException](second.balance.get(10, SECONDS)).getCause.isInstanceOf[InterruptedException])
    waitUntilParked(third.thread)
    gate.open()
    assertEquals(third.balance.get(10, SECONDS), 101)
    // Neither was decided again, as would happen if the third one hadn't waited for the first.
    assertEquals(store.calls { case Call.Write => }, 2)
  }

  test("the first commands of two instances have no key in common in what they write") {
    val store   = newStore()
    val loyalty = Runtime(Loyalty, store).tap(_.close())
    val before  = store.keysOfWrites.size
    List("ann", "bob").foreach(member => loyalty.send(Points(member, Points.Command.Earn(1)), id = "1"))
    store.keysOfWrites.drop(before) match {
      case List(ann, bob) => assertEquals(ann & bob, Set.empty)
      case writes         => fail(s"the two commands made ${writes.size} writes")
    }
  }

  test("a view writes the place of a key in its pages once, and not each time its value changes") {
    val store   = newStore()
    val loyalty = Runtime(RebuildSpec.First, store)
    useRuntimes(loyalty) {
      for (total <- 1 to 2) {
        loyalty.send(Points("ann", Points.Command.Earn(1))): Unit
        eventually(loyalty.read(Earnings("ann")), total)
      }
      assertEquals(store.keysOfWrites.count(_.exists(WatchedStore.isOf(_, "view page"))), 1)
      assertEquals(loyalty.read(Earnings.newest(10)).values, Vector("ann" -> 2))
    }
  }

  test("commands that several runtimes decide at the same time on one instance are each applied") {
    val store  = newStore()
    val stores = List.fill(4)(store.node())
    val banks  = stores.map(Runtime(Bank, _))
    useRuntimes(banks*) {
      meetBeforeNextWrite(stores)
      val balances = runTogether(List.fill(3)(banks).flatten.map(bank => () => deposit(bank, 1)))
      assertEquals(balances.sorted, (1 to 12).toList)
      banks.foreach(bank => assertEquals(bank.query(Account.balance(alice)), 12))
    }
  }

  test("commands that several runtimes decide at the same time on one event-sourced instance are each applied once") {
    val store  = newStore()
    val stores = List.fill(4)(store.node())
    val nodes  = stores.map(Runtime(RebuildSpec.NoView, _))
    useRuntimes(nodes*) {
      meetBeforeNextWrite(stores)
      val balances = runTogether(List.fill(3)(nodes).flatten.map(node => () => node.send(Points("ann", Points.Command.Earn(1)))))
      assertEquals(balances.sorted, (1 to 12).toList)
    }
  }

  test("a rejection, a reply and a query never come from a state that another runtime changed since") {
    val store                                           = newStore()
    val (a, b)                                          = (Runtime(Bank, store.node()), Runtime(Bank, store.node()))
    def withdraw(bank: Runtime[Bank.type], amount: Int) = Abort(bank.send(Account(alice, Command.Withdraw(amount))))
    useRuntimes(a, b) {
      assertEquals(withdraw(a, 5), Left(Account.Insufficient(alice, 0)))
      deposit(b, 10): Unit
      assertEquals(withdraw(a, 5), Right(5))
      assertEquals(withdraw(b, 6), Left(Account.Insufficient(alice, 5)))
      deposit(a, 10): Unit
      assertEquals(b.query(Account.balance(alice)), 15)
      deposit(a, 20): Unit
      assertEquals(Abort(b.send(Account(alice, Command.Withdraw(30)), id = "1")), Right(5))
    }
  }

  test("a page of the instances of an aggregate has what every runtime saved before") {
    val store  = newStore()
    val (a, b) = (Runtime(Bank, store.node()), Runtime(Bank, store.node()))
    useRuntimes(a, b) {
      deposit(a, 1): Unit
      assertEquals(b.query(Account.all.newest(10)), Page(Vector(alice -> 1), None))
      deposit(a, 2): Unit
      assertEquals(b.query(Account.all.newest(10)), Page(Vector(alice -> 3), None))
    }
  }

  test("a command that fails or that changes nothing isn't decided on a state that another runtime changed since") {
    val store                                     = newStore()
    val (a, b)                                    = (Runtime(Faulty, store.node()), Runtime(Faulty, store.node()))
    def sendAverage(faulty: Runtime[Faulty.type]) = faulty.send(Fault("a", Fault.Command.Average))
    useRuntimes(a, b) {
      intercept[ArithmeticException](sendAverage(a)): Unit
      b.send(Fault("a", Fault.Command.Divide(1))): Unit
      assertEquals(sendAverage(a), 100)
      b.send(Fault("a", Fault.Command.Divide(2))): Unit
      assertEquals(sendAverage(a), 75)
    }
  }

  test("when two runtimes decide one command before either saves it, it is applied once and both get its outcome") {
    val shared                                                                                           = newStore()
    val stores                                                                                           = List.fill(2)(shared.node())
    val banks                                                                                            = stores.map(Runtime(Bank, _))
    def both(request: puredomain.Request[Account.type, Account.Insufficient | Account.Closed.type, Int]) = {
      meetBeforeNextWrite(stores)
      runTogether(banks.map(bank => () => Abort(bank.send(request, id = "1"))))
    }
    useRuntimes(banks*) {
      assertEquals(both(Account(alice, Command.Deposit(1))), List.fill(2)(Right(1)))
      val bob = AccountId("bob")
      assertEquals(both(Account(bob, Command.Withdraw(1))), List.fill(2)(Left(Account.Insufficient(bob, 0))))
      assertEquals(banks.head.query(Account.balance(alice)), 1)
    }
  }

  test("a command that is decided again, since another runtime changed its instance, reads the time again") {
    val store   = newStore()
    val ticks   = new AtomicLong
    val (a, b)  = (
      Runtime.withClock(() => ticks.incrementAndGet())(Stopwatches, store),
      Runtime.withClock(() => ticks.incrementAndGet())(Stopwatches, store.node())
    )
    val measure = Stopwatch("a", Stopwatch.Command.Measure)
    val isFirst = new AtomicBoolean(true)
    useRuntimes(a, b) {
      // The other runtime decides between the first decision of this one and its write.
      lazy val other = b.send(measure)
      store.before = { case Call.Write if isFirst.getAndSet(false) => other: Unit }
      val measured   = a.send(measure)
      assert(measured.start.isAfter(other.start), (other, measured))
    }
  }

  test("a state that is equal to the one before it, but not the same, is saved") {
    val store               = newStore()
    val (a, b)              = (Runtime(Baskets, store.node()), Runtime(Baskets, store.node()))
    def weigh(text: String) = Basket("tea", Basket.Command.Weigh(BigDecimal(text)))
    def texts               = List(a, b).map(_.query(Basket.contents("tea")).weight.toString)
    useRuntimes(a, b) {
      a.send(weigh("1.0"))
      a.send(weigh("1.00"))
      assertEquals(texts, List("1.00", "1.00"))
      a.send(weigh("1.000"), id = "1")
      assertEquals(texts, List("1.000", "1.000"))
    }
  }

  test("an instance that is used often isn't loaded for each command, and one is only loaded again when it changed") {
    val shared = newStore()
    val store  = shared.node()
    val (a, b) = (Runtime(Bank, store), Runtime(Bank, shared))
    useRuntimes(a, b) {
      (1 to 10).foreach(_ => deposit(a, 1))
      assertEquals(store.calls { case Call.Get => }, 1)
      deposit(b, 1): Unit
      assertEquals(deposit(a, 1), 12)
      assertEquals(store.calls { case Call.Get => }, 2)
    }
  }
}
