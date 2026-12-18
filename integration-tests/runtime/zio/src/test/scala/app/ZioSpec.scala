package app

import fixtures.*
import fixtures.Account.{Closed, Command, Insufficient}
import kyo.compat.CIO
import zio.{durationInt, Promise, Queue, ZIO}

import crucible.runtime.{Runtime, RuntimeFailure, Store, StoreFailure}

/**
  * A check that the shared runtime works with ZIO. The direct backend's tests cover its behaviour.
  */
abstract class ZioSpec extends munit.ZSuite with Stores {
  import WatchedStore.Call

  private val alice = AccountId("alice")

  private def send[E, A](request: crucible.Request[Account.type, E, A]): ZIO[Runtime[Bank.type], E | RuntimeFailure, A] =
    ZIO.serviceWithZIO[Runtime[Bank.type]](_.send(request, ()))

  testZ("commands succeed with their reply, and fail with their rejection or a failure of the runtime") {
    val pay: ZIO[Runtime[Bank.type], Insufficient | Closed.type | RuntimeFailure, Int] = for {
      _    <- ZIO.foreachParDiscard(1 to 100)(_ => send(Account(alice, Command.Deposit(1))))
      left <- send(Account(alice, Command.Withdraw(40)))
    } yield left
    for {
      store <- ZIO.attemptBlocking(newStore())
      _     <- (for {
                 left    <- pay
                 refused <- send(Account(alice, Command.Withdraw(100))).either
                 _       <- ZIO.succeed { store.before = WatchedStore.down }
                 failed  <- send(Account(alice, Command.Deposit(1))).either
               } yield {
                 assertEquals(left, 60)
                 assertEquals(refused, Left(Insufficient(alice, 60)))
                 failed match {
                   case Left(StoreFailure(cause)) => assertEquals(cause.getMessage, "connection refused")
                   case other                     => fail(s"$other")
                 }
               }).provide(Runtime.layer(Bank, store))
    } yield ()
  }

  testZ("a bug in the model is a defect") {
    ZIO
      .serviceWithZIO[Runtime[Faulty.type]](_.send(Fault("a", Fault.Command.Divide(0)), ()))
      .provide(Runtime.layer(Faulty, Store.inMemory()))
      .exit
      .map(exit => assert(exit.causeOption.exists(_.defects.exists(_.isInstanceOf[ArithmeticException])), exit))
  }

  testZ("views fold in the background, also after a failure, until the layer is released, even when the store doesn't answer") {
    for {
      store    <- ZIO.attemptBlocking(newStore())
      finished <- Queue.unbounded[Unit]
      stuck    <- Promise.make[Nothing, Unit]
      // The first claim dies, and each fold that is done is counted.
      _        <- ZIO.succeed {
                    val folded: PartialFunction[Call, CIO[Unit]] = { case Call.Finish(_) => CIO.lift(finished.offer(()).unit) }
                    store.before = {
                      case Call.Take =>
                        store.before = folded
                        CIO.lift(ZIO.dieMessage("a defect of the store"))
                    }
                  }
      _        <- ZIO
                    .serviceWithZIO[Runtime[Faulty.type]] { faulty =>
                      for {
                        _ <- faulty.send(Fault("bad", Fault.Command.Divide(1)), ())
                        _ <- faulty.send(Fault("good", Fault.Command.Divide(1)), ())
                        _ <- finished.take.repeatN(2)
                        _ <- ZIO.succeed { store.before = { case Call.Take => CIO.lift(stuck.succeed(()) *> ZIO.never) } }
                        _ <- stuck.await
                      } yield ()
                    }
                    .provide(Runtime.layer(Faulty, store))
      claims    = store.calls { case Call.Take => }
      _        <- ZIO.sleep(300.millis)
    } yield assertEquals(store.calls { case Call.Take => }, claims)
  }
}
