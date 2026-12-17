package app

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

import scala.jdk.CollectionConverters.*

import fixtures.*
import fixtures.Refund.Command.Ask
import zio.{durationInt, FiberRef, Promise, Task, Unsafe, ZIO}

import crucible.CallContext
import crucible.runtime.*

/**
  * Policies whose capabilities await `Task`s, which run on the fiber of their job.
  */
class ZioPoliciesSpec extends ZioSuite {

  /**
    * Records each call with its key, then runs `before`.
    */
  final private class ZioTransfers extends Transfers {
    val calls                     = new CopyOnWriteArrayList[(to: String, amount: Int, key: String)]
    @volatile var before: Task[?] = ZIO.unit

    def transfer(to: String, amount: Int)(using call: CallContext): String =
      (ZIO.succeed(calls.add((to, amount, call.key))) *> before.as(s"t-$to-$amount")).await
  }

  final private class ZioNotices extends Notices {
    val told                         = new CopyOnWriteArrayList[(to: String, text: String, key: String)]
    @volatile var before: () => Unit = () => ()

    def tell(to: String, text: String)(using call: CallContext): Unit = ZIO.succeed {
      told.add((to, text, call.key)): Unit
      before()
    }.await
  }

  private def refunding(store: WatchedStore[Kept], transfers: ZioTransfers, notices: ZioNotices) =
    Runtime.layer(Refunding, store, transfers, notices)

  private def runtime = ZIO.service[Runtime[Refunding.type]]

  test("a job rerun after a crash makes its calls again with the same keys, and its sends are applied once") {
    val (store, transfers, notices) = (newStore(), ZioTransfers(), ZioNotices())
    val crashed                     = new AtomicBoolean(false)
    store.lease = Some(scala.concurrent.duration.FiniteDuration(100, "ms"))
    // The write after the first notice is the one that finishes the job.
    notices.before = () => if (notices.told.size == 1) store.crashBeforeNextWrite(crashed)
    run {
      (for {
        refunds <- runtime
        _       <- refunds.send(Refund("ann", Ask(10)))
        _       <- eventually(notices.told.size, 2)
        settled <- refunds.query(Refund.transfers("ann"))
      } yield {
        assert(crashed.get)
        assertEquals(transfers.calls.asScala.map(c => (c.to, c.amount)).toList, List(("ann", 10), ("ann", 10)))
        val (transferred, told) = (transfers.calls.asScala.map(_.key).toList, notices.told.asScala.map(_.key).toList)
        assertEquals((transferred.distinct.size, told.distinct.size), (1, 1))
        assertNotEquals(transferred, told)
        assertEquals(settled, List("t-ann-10"))
      }).provide(refunding(store, transfers, notices))
    }
  }

  test("a capability's Task runs on the job's fiber: it sees the fiber's FiberRefs, and closing the layer interrupts it and stops the policy") {
    val (transfers, notices) = (ZioTransfers(), ZioNotices())
    val origin               = Unsafe.unsafe(unsafe ?=> FiberRef.unsafe.make("none"))
    run {
      for {
        started     <- Promise.make[Nothing, String]
        interrupted <- Promise.make[Nothing, Unit]
        _           <- ZIO.succeed {
                         transfers.before = (origin.get.flatMap(started.succeed) *> ZIO.never).onInterrupt(interrupted.succeed(()))
                       }
        seen        <- origin.locally("the application") {
                         (runtime.flatMap(_.send(Refund("ann", Ask(10)))) *> started.await).provide(refunding(newStore(), transfers, notices))
                       }
        _           <- interrupted.await
        _           <- ZIO.sleep(300.millis)
      } yield {
        assertEquals(seen, "the application")
        assertEquals((transfers.calls.size, notices.told.size), (1, 0))
      }
    }
  }

  List("fails" -> ZIO.fail(new IOException("the bank is down")), "dies" -> ZIO.die(new IOException("the bank is down"))).foreach { (ends, failing) =>
    test(s"a Task that $ends is retried, then becomes a dead letter") {
      val (transfers, notices) = (ZioTransfers(), ZioNotices())
      transfers.before = failing
      run {
        (for {
          refunds <- runtime
          _       <- refunds.send(Refund("ann", Ask(10)))
          _       <- eventually(transfers.calls.size, 3)
          letters <- refunds.deadLetters.repeatUntil(_.nonEmpty)
          dropped <- ZIO.foreach(letters)(refunds.drop)
          left    <- refunds.deadLetters
        } yield {
          assertEquals(letters.map(l => (l.policy, l.id, l.error, l.attempts)), List(("Refunds", "ann", "java.io.IOException: the bank is down", 3)))
          assertEquals(transfers.calls.asScala.map(_.key).distinct.size, 1)
          assertEquals((dropped, left), (List(true), Nil))
        }).provide(refunding(newStore(), transfers, notices))
      }
    }
  }
}
