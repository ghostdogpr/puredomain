package app

import java.util.concurrent.TimeoutException

import fixtures.*
import fixtures.Account.{Closed, Command, Insufficient}
import kyo.compat.CIO
import zio.{durationInt, Cause, Exit, IO, Promise, Unsafe, ZIO}

import crucible.runtime.{Runtime, RuntimeFailure, Store, StoreFailure}

/**
  * A check that the shared runtime works with ZIO. The direct backend's tests cover its behaviour.
  */
class ZioSpec extends munit.FunSuite with InMemory {
  import WatchedStore.Call

  private val alice = AccountId("alice")

  private def run[A](effect: IO[Any, A]): A = {
    val exit = Unsafe.unsafe { unsafe ?=>
      zio.Runtime.default.unsafe.run(effect.disconnect.timeoutFailCause(Cause.die(new TimeoutException))(10.seconds))
    }
    exit match {
      case Exit.Success(a)     => a
      case Exit.Failure(cause) => fail(cause.prettyPrint)
    }
  }

  private def send[E, A](request: crucible.Request[Account.type, E, A]): ZIO[Runtime[Bank.type], E | RuntimeFailure, A] =
    ZIO.serviceWithZIO[Runtime[Bank.type]](_.send(request, ()))

  test("commands succeed with their reply, and fail with their rejection or a failure of the runtime") {
    val store                                                                          = newStore()
    val pay: ZIO[Runtime[Bank.type], Insufficient | Closed.type | RuntimeFailure, Int] = for {
      _    <- ZIO.foreachParDiscard(1 to 100)(_ => send(Account(alice, Command.Deposit(1))))
      left <- send(Account(alice, Command.Withdraw(40)))
    } yield left
    run {
      (for {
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
    }
  }

  test("a bug in the model is a defect") {
    val exit = run(
      ZIO
        .serviceWithZIO[Runtime[Faulty.type]](_.send(Fault("a", Fault.Command.Divide(0)), ()))
        .provide(Runtime.layer(Faulty, Store.inMemory()))
        .exit
    )
    assert(exit.causeOption.exists(_.defects.exists(_.isInstanceOf[ArithmeticException])), exit)
  }

  test("views fold in the background, also after a failure, until the layer is released, even when the store doesn't answer") {
    val store         = newStore()
    def folds(n: Int) =
      ZIO.succeed(store.calls { case Call.Finish(_) => }).repeat(zio.Schedule.recurUntil[Int](_ >= n) && zio.Schedule.spaced(10.millis))
    store.before = {
      case Call.Take =>
        store.before = PartialFunction.empty
        CIO.lift(ZIO.dieMessage("a defect of the store"))
    }
    run {
      ZIO
        .serviceWithZIO[Runtime[Faulty.type]] { faulty =>
          for {
            _     <- faulty.send(Fault("bad", Fault.Command.Divide(1)), ())
            _     <- faulty.send(Fault("good", Fault.Command.Divide(1)), ())
            _     <- folds(3)
            stuck <- Promise.make[Nothing, Unit]
            _     <- ZIO.succeed { store.before = { case Call.Take => CIO.lift(stuck.succeed(()) *> ZIO.never) } }
            _     <- stuck.await
          } yield ()
        }
        .provide(Runtime.layer(Faulty, store))
    }
    val claims        = store.calls { case Call.Take => }
    Thread.sleep(300)
    assertEquals(store.calls { case Call.Take => }, claims)
  }
}
