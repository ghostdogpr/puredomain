package app

import fixtures.*
import fixtures.Account.{Closed, Command, Insufficient}
import zio.ZIO

import puredomain.Page
import puredomain.runtime.{IdReuse, RuntimeFailure, StoreFailure, ZioRuntime}

class ZioSpec extends munit.ZSuite with InMemory {
  private val alice = AccountId("alice")

  private def send[E, A](request: puredomain.Request[Account.type, E, A]): ZIO[ZioRuntime[Bank.type], E | RuntimeFailure, A] =
    ZIO.serviceWithZIO[ZioRuntime[Bank.type]](_.send(request, ()))

  testZ("commands succeed with their reply, and fail with their rejection or a failure of the runtime") {
    val pay: ZIO[ZioRuntime[Bank.type], Insufficient | Closed.type | RuntimeFailure, Int] = for {
      _    <- ZIO.foreachParDiscard(1 to 10)(_ => send(Account(alice, Command.Deposit(1))))
      left <- send(Account(alice, Command.Withdraw(4)))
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
                 assertEquals(left, 6)
                 assertEquals(refused, Left(Insufficient(alice, 6)))
                 assertEquals(reuse, Left(IdReuse("Account", "AccountId(alice)", "1")))
                 failed match {
                   case Left(StoreFailure(cause)) => assertEquals(cause.getMessage, "connection refused")
                   case other                     => fail(s"$other")
                 }
               }).provide(ZioRuntime.layer(Bank, store))
    } yield ()
  }

  testZ("a transaction succeeds with its reply, and fails with its rejection") {
    val bob                                                                                                             = AccountId("bob")
    def pay(amount: Int): ZIO[ZioRuntime[Banking.type], SameAccount | Insufficient | Closed.type | RuntimeFailure, Int] =
      ZIO.serviceWithZIO[ZioRuntime[Banking.type]](_.send(Transfer(alice, bob, amount)))
    for {
      store <- ZIO.attemptBlocking(newStore())
      _     <- (for {
                 _       <- ZIO.serviceWithZIO[ZioRuntime[Banking.type]](_.send(Account(alice, Command.Deposit(10))))
                 left    <- pay(4)
                 refused <- pay(100).either
               } yield assertEquals((left, refused), (6, Left(Insufficient(alice, 6))))).provide(ZioRuntime.layer(Banking, store))
    } yield ()
  }

  testZ("a deletion succeeds once the instance is new again, and fails with a failure of the runtime") {
    for {
      store <- ZIO.attemptBlocking(newStore())
      _     <- (for {
                 bank    <- ZIO.service[ZioRuntime[Bank.type]]
                 _       <- bank.send(Account(alice, Command.Deposit(10)))
                 _       <- bank.delete(Account, alice)
                 balance <- bank.query(Account.balance(alice))
                 _       <- ZIO.succeed { store.before = WatchedStore.down }
                 failed  <- bank.delete(Account, alice).either
               } yield assertEquals((balance, failed.left.map(_.isInstanceOf[StoreFailure])), (0, Left(true)))).provide(ZioRuntime.layer(Bank, store))
    } yield ()
  }

  testZ("a page of a view is a value, or a failure of the runtime") {
    val page: ZIO[ZioRuntime[Loyalty.type], RuntimeFailure, Page[(String, Int)]] =
      ZIO.serviceWithZIO[ZioRuntime[Loyalty.type]](_.read(Earnings.newest(10)))
    for {
      store <- ZIO.attemptBlocking(newStore())
      _     <- (for {
                 empty  <- page
                 _      <- ZIO.succeed { store.before = WatchedStore.down }
                 failed <- page.either
               } yield {
                 assertEquals(empty, Page(Vector.empty, None))
                 assert(failed.left.exists(_.isInstanceOf[StoreFailure]), failed)
               }).provide(ZioRuntime.layer(Loyalty, store))
    } yield ()
  }

  testZ("a page of the instances of an aggregate is a value, or a failure of the runtime") {
    val page: ZIO[ZioRuntime[Bank.type], RuntimeFailure, Page[(AccountId, Int)]] =
      ZIO.serviceWithZIO[ZioRuntime[Bank.type]](_.query(Account.all.newest(10)))
    for {
      store <- ZIO.attemptBlocking(newStore())
      _     <- (for {
                 _      <- send(Account(alice, Command.Deposit(1)))
                 first  <- page
                 _      <- ZIO.succeed { store.before = WatchedStore.down }
                 failed <- page.either
               } yield {
                 assertEquals(first, Page(Vector(alice -> 1), None))
                 assert(failed.left.exists(_.isInstanceOf[StoreFailure]), failed)
               }).provide(ZioRuntime.layer(Bank, store))
    } yield ()
  }

  testZ("a bug in the model is a defect") {
    ZIO
      .serviceWithZIO[ZioRuntime[Faulty.type]](_.send(Fault("a", Fault.Command.Divide(0)), ()))
      .provide(ZioRuntime.layer(Faulty, newStore()))
      .exit
      .map(exit => assert(exit.causeOption.exists(_.defects.exists(_.isInstanceOf[ArithmeticException])), exit))
  }
}
