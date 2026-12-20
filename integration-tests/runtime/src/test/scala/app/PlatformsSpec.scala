package app

import scala.concurrent.Promise

import fixtures.*
import fixtures.Refund.Command.Ask

import crucible.CallKey
import crucible.runtime.*

/**
  * The runtime on each platform, on the store in memory.
  */
class PlatformsSpec extends munit.FunSuite {

  test("a runtime sends commands and answers queries, and its policies react in the background") {
    val told      = Promise[String]()
    val transfers = new Transfers {
      def transfer(to: String, amount: Int)(using call: CallKey): String = s"t-$to-$amount"
    }
    val notices   = new Notices {
      def tell(to: String, text: String)(using call: CallKey): Unit = told.trySuccess(text): Unit
    }
    val refunding = Runtime(Refunding, Store.inMemory(), transfers, notices)
    refunding.send(Refund("ann", Ask(10)))
    // It may run in the policy's handling, which closing the runtime doesn't wait for.
    told.future.map { text =>
      try assertEquals((text, refunding.query(Refund.transfers("ann"))), ("refunded 10", List("t-ann-10")))
      finally refunding.close()
    }(using munitExecutionContext)
  }

  test("a decision reads the clock once, and another runtime reads back the time that it keeps") {
    val store  = Store.inMemory()
    val (a, b) = (Runtime(Stopwatches, store), Runtime(Stopwatches, store))
    try {
      val before   = System.currentTimeMillis()
      val measured = a.send(Stopwatch("a", Stopwatch.Command.Measure))
      assertEquals(measured.end, measured.start)
      assert(before <= measured.start.toEpochMilli && measured.start.toEpochMilli <= System.currentTimeMillis(), measured)
      assertEquals(b.query(Stopwatch.last("a")), measured)
    } finally {
      a.close()
      b.close()
    }
  }

  test("a case without fields can get its first one in a newer version of a model, and an older version still reads it") {
    val (older, newer) = (summon[Json[Older.Event]], summon[Json[Newer.Event]])
    assertEquals(newer.decode(older.encode(Older.Event.Closed)), Newer.Event.Closed(None))
    assertEquals(older.decode(newer.encode(Newer.Event.Closed(Some("late")))), Older.Event.Closed)
  }
}

object Older {
  enum Event { case Opened, Closed }
}

object Newer {
  enum Event {
    case Opened
    case Closed(reason: Option[String])
  }
}
