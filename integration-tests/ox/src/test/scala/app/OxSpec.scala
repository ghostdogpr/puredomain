package app

import java.io.IOException
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch}
import java.util.concurrent.TimeUnit.SECONDS

import scala.jdk.CollectionConverters.*

import fixtures.*
import fixtures.Refund.Command.Ask
import ox.{fork, never, supervised, useCloseableInScope, Ox}

import puredomain.CallKey
import puredomain.runtime.*

// Only covers what depends on Ox. The tests of the runtime cover the rest.
class OxSpec extends RuntimeSuite with InMemory {

  // Records the key of each call, then runs `pay`.
  final private class OxTransfers(pay: (String, Int) => String) extends Transfers {
    private val keys = new ConcurrentLinkedQueue[String]

    def transfer(to: String, amount: Int)(using call: CallKey): String = {
      keys.add(call.key): Unit
      pay(to, amount)
    }

    def calls: List[String] = keys.asScala.toList
  }

  final private class FakeNotices extends Notices {
    private val texts = new ConcurrentLinkedQueue[String]

    def tell(to: String, text: String)(using CallKey): Unit = texts.add(text): Unit

    def told: List[String] = texts.asScala.toList
  }

  private def refundingInScope(transfers: Transfers, notices: Notices)(using Ox): Runtime[Quick.Refunding.type] =
    useCloseableInScope(Runtime(Quick.Refunding, newStore(), transfers, notices))

  test("a capability runs forks in a scope of its own, and the policy uses their results") {
    val notices   = new FakeNotices
    val transfers = new OxTransfers((to, amount) =>
      supervised {
        val payee = fork(s"t-$to")
        val sum   = fork(amount.toString)
        s"${payee.join()}-${sum.join()}"
      }
    )
    supervised {
      val refunding = refundingInScope(transfers, notices)
      refunding.send(Refund("ann", Ask(10)))
      eventually(notices.told, List("refunded 10"))
      assertEquals(refunding.query(Refund.transfers("ann")), List("t-ann-10"))
    }
  }

  test("the end of the application's scope closes the runtime, which interrupts the forks of a capability and stops the policy") {
    val (started, stopped) = (new CountDownLatch(2), new CountDownLatch(2))
    val notices            = new FakeNotices
    def hang(): Nothing    =
      try {
        started.countDown()
        never
      } finally stopped.countDown()
    val transfers          = new OxTransfers((_, _) =>
      supervised {
        val other = fork(hang())
        fork(hang()).join()
        other.join()
      }
    )
    supervised {
      refundingInScope(transfers, notices).send(Refund("ann", Ask(10)))
      assert(started.await(10, SECONDS))
    }
    assertEquals((stopped.getCount, transfers.calls.size, notices.told), (0L, 1, Nil))
  }

  private def assertDeadLetter(pay: Ox ?=> String, error: String): Unit = {
    val notices = new FakeNotices
    supervised {
      val transfers = new OxTransfers((_, _) => pay)
      val refunding = refundingInScope(transfers, notices)
      refunding.send(Refund("ann", Ask(10)))
      eventually(refunding.deadLetters.map(l => (l.error.take(error.length), l.attempts)), List((error, 3)))
      assertEquals((transfers.calls.size, transfers.calls.distinct.size, notices.told), (3, 1, Nil))
    }
  }

  test("a capability whose fork fails is retried, then becomes a dead letter with the error of the fork") {
    assertDeadLetter(
      supervised {
        fork(throw new IOException("the bank is down")): Unit
        never
      },
      "java.io.IOException: the bank is down"
    )
  }

  test("a capability can't fork in the application's scope, since policies run on the threads of the runtime") {
    assertDeadLetter(fork("t-ann-10").join(), "java.lang.IllegalStateException: Forks can only be started inside a running concurrency scope")
  }
}
