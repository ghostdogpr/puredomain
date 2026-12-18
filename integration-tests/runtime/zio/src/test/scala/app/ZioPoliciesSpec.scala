package app

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.duration.FiniteDuration

import fixtures.*
import fixtures.Refund.Command.Ask
import zio.{durationInt, Chunk, FiberRef, Promise, Ref, Schedule, Task, ZIO}

import crucible.CallContext
import crucible.runtime.*

/**
  * Policies whose capabilities await `Task`s, which run on the fiber of their job.
  */
abstract class ZioPoliciesSpec extends munit.ZSuite with Stores {

  private type Transfer = (to: String, amount: Int, key: String)
  private type Notice   = (to: String, text: String, key: String)

  /**
    * Records each call with its key in `calls`, then runs `before`.
    */
  final private class ZioTransfers(calls: Ref[Chunk[Transfer]], before: Task[Unit]) extends Transfers {
    def transfer(to: String, amount: Int)(using call: CallContext): String =
      (calls.update(_ :+ (to, amount, call.key)) *> before.as(s"t-$to-$amount")).await
  }

  final private class ZioNotices(told: Ref[Chunk[Notice]], before: Task[Unit]) extends Notices {
    def tell(to: String, text: String)(using call: CallContext): Unit = (told.update(_ :+ (to, text, call.key)) *> before).await
  }

  private def refundingLayer(store: WatchedStore[Kept], transfers: ZioTransfers, notices: ZioNotices) =
    Runtime.layer(Refunding, store, transfers, notices)

  private def refunds = ZIO.service[Runtime[Refunding.type]]

  testZ("a job rerun after a crash makes its calls again with the same keys, and its sends are applied once") {
    for {
      store  <- ZIO.attemptBlocking(newStore())
      calls  <- Ref.make(Chunk.empty[Transfer])
      told   <- Ref.make(Chunk.empty[Notice])
      rerun  <- Promise.make[Nothing, Unit]
      crashed = new AtomicBoolean(false)
      // The write after the first notice is the one that finishes the job.
      notices =
        ZioNotices(told, told.get.flatMap(all => if (all.size == 1) ZIO.succeed(store.crashBeforeNextWrite(crashed)) else rerun.succeed(()).unit))
      _      <- ZIO.succeed { store.lease = Some(FiniteDuration(100, "ms")) }
      _      <- (for {
                  refunds  <- refunds
                  _        <- refunds.send(Refund("ann", Ask(10)))
                  _        <- rerun.await
                  settled  <- refunds.query(Refund.transfers("ann"))
                  made     <- calls.get
                  notified <- told.get
                } yield {
                  assert(crashed.get)
                  assertEquals(made.map(c => (c.to, c.amount)).toList, List(("ann", 10), ("ann", 10)))
                  val (transferred, keys) = (made.map(_.key).toList, notified.map(_.key).toList)
                  assertEquals((transferred.distinct.size, keys.distinct.size), (1, 1))
                  assertNotEquals(transferred, keys)
                  assertEquals(settled, List("t-ann-10"))
                }).provide(refundingLayer(store, ZioTransfers(calls, ZIO.unit), notices))
    } yield ()
  }

  testZ("a capability's Task runs on the job's fiber: it sees the fiber's FiberRefs, and closing the layer interrupts it and stops the policy") {
    ZIO.scoped {
      for {
        origin      <- FiberRef.make("none")
        started     <- Promise.make[Nothing, String]
        interrupted <- Promise.make[Nothing, Unit]
        calls       <- Ref.make(Chunk.empty[Transfer])
        told        <- Ref.make(Chunk.empty[Notice])
        store       <- ZIO.attemptBlocking(newStore())
        transfers    = ZioTransfers(calls, (origin.get.flatMap(started.succeed) *> ZIO.never).onInterrupt(interrupted.succeed(())))
        seen        <-
          origin.locally("the application") {
            (refunds.flatMap(_.send(Refund("ann", Ask(10)))) *> started.await).provide(refundingLayer(store, transfers, ZioNotices(told, ZIO.unit)))
          }
        _           <- interrupted.await
        _           <- ZIO.sleep(300.millis)
        made        <- calls.get
        notified    <- told.get
      } yield {
        assertEquals(seen, "the application")
        assertEquals((made.size, notified.size), (1, 0))
      }
    }
  }

  List("fails" -> ZIO.fail(new IOException("the bank is down")), "dies" -> ZIO.die(new IOException("the bank is down"))).foreach { (ends, failing) =>
    testZ(s"a Task that $ends is retried, then becomes a dead letter") {
      for {
        store <- ZIO.attemptBlocking(newStore())
        calls <- Ref.make(Chunk.empty[Transfer])
        told  <- Ref.make(Chunk.empty[Notice])
        _     <- (for {
                   refunds <- refunds
                   _       <- refunds.send(Refund("ann", Ask(10)))
                   letters <- refunds.deadLetters.repeat(Schedule.recurUntil[List[DeadLetter]](_.nonEmpty) <* Schedule.spaced(10.millis))
                   dropped <- ZIO.foreach(letters)(refunds.drop)
                   left    <- refunds.deadLetters
                   made    <- calls.get
                 } yield {
                   assertEquals(
                     letters.map(l => (l.policy, l.id, l.error, l.attempts)),
                     List(("Refunds", "ann", "java.io.IOException: the bank is down", 3))
                   )
                   assertEquals(made.size, 3)
                   assertEquals(made.map(_.key).distinct.size, 1)
                   assertEquals((dropped, left), (List(true), Nil))
                 }).provide(refundingLayer(store, ZioTransfers(calls, failing), ZioNotices(told, ZIO.unit)))
      } yield ()
    }
  }
}
