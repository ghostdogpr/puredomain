package app

import java.io.IOException

import scala.concurrent.duration.*
import scala.util.chaining.*

import fixtures.{Account, AccountId, Bank, Earnings, Loyalty, Points}

import puredomain.runtime.{Abort, Runtime, Settings}

// How long runtimes keep the outcomes of the commands that the application sends with an id.
abstract class OutcomesSpec extends RuntimeSuite {

  // A runtime removes the old outcomes when it starts, so a test opens another one to remove them.
  test("a command sent again with its id is a new command once a runtime has removed its outcome") {
    val nodes     = { val first = newStore(); first :: List.fill(2)(first.node()) }
    val settings  = List(Duration.Zero, 1.hour, Duration.Inf).map(Settings(_))
    val banks     = nodes.zip(settings).map((node, settings) => Runtime(Bank, node, settings))
    // Then they don't remove anything.
    banks.foreach(_.close())
    def deposit() =
      banks.zipWithIndex.map((bank, n) => Abort(bank.send(Account(AccountId("alice"), Account.Command.Deposit(10)), id = n.toString)))
    (1 to 2).foreach(_ => assertEquals(deposit(), List(10, 20, 30).map(Right(_))))
    useRuntimes(Runtime(Bank, nodes.head.node()))(eventually(nodes.map(_.outcomes), List(0, 1, 1)))
    (1 to 2).foreach(_ => assertEquals(deposit(), List(40, 20, 30).map(Right(_))))
  }

  test("a runtime that is late to remove an old outcome keeps the one of a command that was sent again with its id meanwhile") {
    val (store, gate)                     = (newStore(), new Gate)
    val alice                             = AccountId("alice")
    def open(keepOutcomes: Duration)      = Runtime(Bank, store.node(), Settings(keepOutcomes)).tap(_.close())
    def deposit(bank: Runtime[Bank.type]) = Abort(bank.send(Account(alice, Account.Command.Deposit(10)), id = "1"))
    val (first, second)                   = (open(Duration.Zero), open(Duration.Inf))
    deposit(first): Unit
    // It waits between taking the outcome and removing it.
    store.before = { case WatchedStore.Call.Sweep if store.calls { case WatchedStore.Call.Sweep => } == 2 => gate.pass() }
    useRuntimes(Runtime(Bank, store)) {
      gate.waitUntilReached()
      second.delete(Account, alice)
      assertEquals(deposit(second), Right(10))
      gate.open()
      eventually(store.isIdle, true)
      assertEquals(deposit(second), Right(10))
      assertEquals(second.query(Account.balance(alice)), 10)
    }
  }

  test("a runtime removes many old outcomes one part after the other") {
    val store = newStore()
    val bank  = Runtime(Bank, store, Settings(keepOutcomes = Duration.Zero)).tap(_.close())
    runTogether((1 to 1100).map(n => () => Abort(bank.send(Account(AccountId(s"${n % 50}"), Account.Command.Deposit(1)), id = n.toString)))): Unit
    assertEquals(store.outcomes, 1100)
    useRuntimes(Runtime(Bank, store.node()))(eventually(store.outcomes, 0))
  }

  test("a runtime that fails to remove the old outcomes still does its other work") {
    val store   = newStore()
    store.before = { case WatchedStore.Call.Sweep => throw new IOException("connection refused") }
    val loyalty = Runtime(Loyalty, store)
    useRuntimes(loyalty) {
      eventually(store.calls { case WatchedStore.Call.Sweep => }, 1)
      loyalty.send(Points("ann", Points.Command.Earn(1))): Unit
      eventually(loyalty.read(Earnings("ann")), 1)
    }
  }
}
