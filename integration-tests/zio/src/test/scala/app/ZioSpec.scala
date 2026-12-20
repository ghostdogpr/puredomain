package app

import fixtures.*
import fixtures.Account.{Closed, Command, Insufficient}
import zio.ZIO

import crucible.runtime.{IdReuse, RuntimeFailure, Store, StoreFailure, ZioRuntime}

/**
  * A check that the runtime works with ZIO. The tests of the runtime cover its behaviour.
  */
abstract class ZioSpec extends munit.ZSuite with Stores {
  private val alice = AccountId("alice")

  private def send[E, A](request: crucible.Request[Account.type, E, A]): ZIO[ZioRuntime[Bank.type], E | RuntimeFailure, A] =
    ZIO.serviceWithZIO[ZioRuntime[Bank.type]](_.send(request, ()))

  testZ("commands succeed with their reply, and fail with their rejection or a failure of the runtime") {
    val pay: ZIO[ZioRuntime[Bank.type], Insufficient | Closed.type | RuntimeFailure, Int] = for {
      _    <- ZIO.foreachParDiscard(1 to 100)(_ => send(Account(alice, Command.Deposit(1))))
      left <- send(Account(alice, Command.Withdraw(40)))
    } yield left
    for {
      store <- ZIO.attemptBlocking(newStore())
      _     <- (for {
                 left    <- pay
                 refused <- send(Account(alice, Command.Withdraw(100))).either
                 deposit  = Account(alice, Command.Deposit(1))
                 _       <- ZIO.serviceWithZIO[ZioRuntime[Bank.type]](_.send(deposit, (), id = "1"))
                 reuse   <- ZIO.serviceWithZIO[ZioRuntime[Bank.type]](_.send(Account(alice, Command.Withdraw(1)), (), id = "1")).either
                 _       <- ZIO.succeed { store.before = WatchedStore.down }
                 failed  <- send(deposit).either
               } yield {
                 assertEquals(left, 60)
                 assertEquals(refused, Left(Insufficient(alice, 60)))
                 assertEquals(reuse, Left(IdReuse("Account", "AccountId(alice)", "1")))
                 failed match {
                   case Left(StoreFailure(cause)) => assertEquals(cause.getMessage, "connection refused")
                   case other                     => fail(s"$other")
                 }
               }).provide(ZioRuntime.layer(Bank, store))
    } yield ()
  }

  testZ("a bug in the model is a defect") {
    ZIO
      .serviceWithZIO[ZioRuntime[Faulty.type]](_.send(Fault("a", Fault.Command.Divide(0)), ()))
      .provide(ZioRuntime.layer(Faulty, Store.inMemory()))
      .exit
      .map(exit => assert(exit.causeOption.exists(_.defects.exists(_.isInstanceOf[ArithmeticException])), exit))
  }
}
