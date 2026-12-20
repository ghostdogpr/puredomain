package app

import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}

import fixtures.*
import fixtures.Account.Command

import crucible.runtime.*

abstract class ConcurrencySpec extends RuntimeSuite {
  import WatchedStore.Call

  private val alice = AccountId("alice")

  private def deposit(bank: Runtime[Bank.type], amount: Int): Int =
    Abort(bank.send(Account(alice, Command.Deposit(amount)))).fold(r => fail(s"rejected: $r"), identity)

  // Makes each node wait for the others before its next write, so that they decide on the same state.
  private def meetBeforeNextWrite(stores: List[WatchedStore]): Unit = {
    val barrier = new CyclicBarrier(stores.size)
    stores.foreach { store =>
      val isFirst = new AtomicBoolean(true)
      store.before = { case Call.Write if isFirst.getAndSet(false) => barrier.await(10, SECONDS): Unit }
    }
  }

  test("commands that several runtimes decide at the same time on one instance are each applied") {
    val store  = newStore()
    val stores = List.fill(4)(store.node())
    val banks  = stores.map(Runtime(Bank, _))
    useRuntimes(banks*) {
      meetBeforeNextWrite(stores)
      val balances = runTogether(List.fill(10)(banks).flatten.map(bank => () => deposit(bank, 1)))
      assertEquals(balances.sorted, (1 to 40).toList)
      banks.foreach(bank => assertEquals(bank.query(Account.balance(alice)), 40))
    }
  }

  test("commands that several runtimes decide at the same time on one event-sourced instance are each applied once") {
    val store  = newStore()
    val stores = List.fill(4)(store.node())
    val nodes  = stores.map(Runtime(RebuildSpec.NoView, _))
    useRuntimes(nodes*) {
      meetBeforeNextWrite(stores)
      val balances = runTogether(List.fill(10)(nodes).flatten.map(node => () => node.send(Points("ann", Points.Command.Earn(1)))))
      assertEquals(balances.sorted, (1 to 40).toList)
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

  test("an event-sourced instance reads the events that another runtime emitted since") {
    val store  = newStore()
    val (a, b) = (Runtime(Loyalty, store.node()), Runtime(Loyalty, store.node()))
    import Points.Command.*
    useRuntimes(a, b) {
      assertEquals(a.send(Points("ann", Earn(5))), 5)
      assertEquals(b.send(Points("ann", Earn(5))), 10)
      assertEquals(b.send(Points("ann", Earn(1))), 11)
      assertEquals(Abort(a.send(Points("ann", Spend(11)))), Right(0))
      assertEquals(Abort(b.send(Points("ann", Spend(1)))), Left(Points.NotEnough(0)))
    }
  }

  test("when two runtimes decide one command before either saves it, it is applied once and both get its outcome") {
    val shared                                                                                         = newStore()
    val stores                                                                                         = List.fill(2)(shared.node())
    val banks                                                                                          = stores.map(Runtime(Bank, _))
    def both(request: crucible.Request[Account.type, Account.Insufficient | Account.Closed.type, Int]) = {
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
    // Each time that a runtime reads is later than those that were read before.
    val ticks   = new AtomicLong
    val (a, b)  = (
      Runtime.withClock(() => ticks.incrementAndGet())(Stopwatches, store),
      Runtime.withClock(() => ticks.incrementAndGet())(Stopwatches, store.node())
    )
    val measure = Stopwatch("a", Stopwatch.Command.Measure)
    val isFirst = new AtomicBoolean(true)
    useRuntimes(a, b) {
      // The other runtime decides after the first decision of this one.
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
      Abort(a.send(weigh("1.000"), id = "1")): Unit
      assertEquals(texts, List("1.000", "1.000"))
    }
  }

  test("an instance that is used often isn't loaded for each command, and one is only loaded again when it changed") {
    val shared = newStore()
    val store  = shared.node()
    val (a, b) = (Runtime(Bank, store), Runtime(Bank, shared))
    useRuntimes(a, b) {
      (1 to 50).foreach(_ => deposit(a, 1))
      assertEquals(store.calls { case Call.Get => }, 1)
      deposit(b, 1): Unit
      assertEquals(deposit(a, 1), 52)
      assertEquals(store.calls { case Call.Get => }, 2)
    }
  }
}
