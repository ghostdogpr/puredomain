package app

import java.io.IOException

import fixtures.*
import fixtures.Refund.Command.Ask
import zio.{durationInt, Chunk, FiberRef, Promise, Ref, Schedule, Task, ZIO}

import crucible.CallKey
import crucible.runtime.*

/**
  * Policies whose capabilities await `Task`s, which run with the ZIO runtime of the fiber that built the layer.
  */
class ZioPoliciesSpec extends munit.ZSuite with InMemory {

  /**
    * Records the key of each call in `keys`, then runs `before`.
    */
  final private class ZioTransfers(keys: Ref[Chunk[String]], before: Task[Unit]) extends Transfers {
    def transfer(to: String, amount: Int)(using call: CallKey): String = (keys.update(_ :+ call.key) *> before.as(s"t-$to-$amount")).await
  }

  final private class ZioNotices(notice: Task[Unit]) extends Notices {
    def tell(to: String, text: String)(using call: CallKey): Unit = notice.await
  }

  private def refundingLayer(store: WatchedStore, transfers: Transfers, notices: ZioNotices) =
    ZioRuntime.layer(Quick.Refunding, store, transfers, notices)

  private def refunds = ZIO.service[ZioRuntime[Quick.Refunding.type]]

  testZ(
    "closing the layer interrupts a capability's Task, even after a blocking call in it or when the layer isn't interruptible, and stops the policy"
  ) {
    for {
      interrupted <- Promise.make[Nothing, Unit]
      keys        <- Ref.make(Chunk.empty[String])
      told        <- Ref.make(false)
      store       <- ZIO.attemptBlocking(newStore())
      gate         = new Gate
      waiting     <- Promise.make[Nothing, Unit]
      // The call would swallow the interruption of the policy's thread if it ran there. It ends once the Task is interrupted.
      blocking     = waiting.await *> ZIO.succeed(gate.passInterrupted())
      hanging      = (blocking &> (waiting.succeed(()) *> ZIO.never).onInterrupt(ZIO.succeed(gate.open()))).onInterrupt(interrupted.succeed(()))
      _           <- (refunds.flatMap(_.send(Refund("ann", Ask(10)))) *> ZIO.attemptBlocking(gate.waitUntilReached()))
                       .provide(refundingLayer(store, ZioTransfers(keys, hanging), ZioNotices(told.set(true))))
                       .uninterruptible
      _           <- interrupted.await
      made        <- keys.get
      notified    <- told.get
    } yield assertEquals((made.size, notified), (1, false))
  }

  testZ("the Tasks of two layers that run at once each see the FiberRefs of the fiber that built their layer, and the policies use their results") {
    def reporting(origin: FiberRef[String]) = for {
      seen  <- Promise.make[Nothing, String]
      keys  <- Ref.make(Chunk.empty[String])
      store <- ZIO.attemptBlocking(newStore())
    } yield (seen, refundingLayer(store, ZioTransfers(keys, ZIO.unit), ZioNotices(origin.get.flatMap(seen.succeed).unit)))
    ZIO.scoped {
      for {
        origin               <- FiberRef.make("none")
        (seenFirst, first)   <- reporting(origin)
        (seenSecond, second) <- reporting(origin)
        one                  <- origin.locally("first")(first.build)
        other                <- origin.locally("second")(second.build)
        _                    <- one.get.send(Refund("ann", Ask(10))) *> other.get.send(Refund("bob", Ask(20)))
        seen                 <- seenFirst.await.zip(seenSecond.await)
        transfers            <- one.get.query(Refund.transfers("ann"))
      } yield assertEquals((seen, transfers), (("first", "second"), List("t-ann-10")))
    }
  }

  test("a Task can only be awaited by a policy that a runtime runs") {
    assertEquals(
      intercept[IllegalStateException](ZIO.unit.await).getMessage,
      "A Task can only be awaited by a policy that a ZioRuntime runs."
    )
  }

  List(
    ("fails", new IOException("the bank is down"), ZIO.fail(_: Throwable)),
    ("dies", new IOException("the bank is down"), ZIO.die(_: Throwable)),
    ("dies while another runs", new IOException("the bank is down"), ZIO.die(_: Throwable) <&> ZIO.never),
    ("dies with an Error", new AssertionError("the bank is down"), ZIO.die(_: Throwable))
  ).foreach { (ends, error, end) =>
    testZ(s"a Task that $ends is retried, then becomes a dead letter") {
      for {
        store <- ZIO.attemptBlocking(newStore())
        keys  <- Ref.make(Chunk.empty[String])
        _     <- (for {
                   refunds <- refunds
                   _       <- refunds.send(Refund("ann", Ask(10)))
                   letters <- refunds.deadLetters.repeat(Schedule.recurUntil[List[DeadLetter]](_.nonEmpty) <* Schedule.spaced(10.millis))
                   dropped <- ZIO.foreach(letters)(refunds.drop)
                   left    <- refunds.deadLetters
                   made    <- keys.get
                 } yield {
                   assertEquals(
                     letters.map(l => (l.policy, l.instance, l.error, l.attempts)),
                     List(("Refunds", "ann", error.toString, 3))
                   )
                   assertEquals(made.size, 3)
                   assertEquals(made.distinct.size, 1)
                   assertEquals((dropped, left), (List(true), Nil))
                 }).provide(refundingLayer(store, ZioTransfers(keys, end(error)), ZioNotices(ZIO.unit)))
      } yield ()
    }
  }
}
