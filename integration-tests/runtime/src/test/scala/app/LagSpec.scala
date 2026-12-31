package app

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration.*
import scala.util.Try
import scala.util.chaining.*

import fixtures.{Earnings, Points}
import fixtures.Points.Command.{Earn, Spend}

import puredomain.{CallKey, Model, Retries, Subscriber, Transaction}
import puredomain.runtime.*

class LagSpec extends RuntimeSuite with InMemory {
  import LagSpec.*
  import WatchedStore.Call

  private val hour = puredomain.hour(1)

  final private class FakeCarrier(run: Int => Unit) extends Carrier {
    private val calls                                   = new AtomicInteger
    def ship(parcel: String)(using call: CallKey): Unit = run(calls.incrementAndGet())
  }

  private object NoMailbox extends Mailbox {
    def write(parcel: String)(using CallKey): Unit = ()
  }

  // Work done at or after `time` cannot have accumulated more lag than this.
  private def since(time: Long): FiniteDuration = (System.currentTimeMillis() - time).millis

  test("a policy is late by the age of the oldest event that it hasn't finished, also when it is behind others, and the other parts aren't") {
    val (store, gates)  = (newStore(), List.fill(3)(new Gate))
    val parcels         = Runtime.withLease(3.seconds)(Parcels, store, FakeCarrier(n => gates(n - 1).pass()), NoMailbox)
    val observer        = Runtime(Parcels, store.node(), FakeCarrier(_ => ()), NoMailbox).tap(_.close())
    def lag             = observer.lag(Shipping)
    def send(): Unit    = parcels.send(Parcel("a", Parcel.Command.Send(deadline = hour)))
    def others          = List(observer.lag(Parcel), observer.lag(Tracking), observer.lag(Letters))
    def isIdle: Boolean = lag == Duration.Zero && others.forall(_ == Duration.Zero)
    assert(isIdle)
    useRuntimes(parcels) {
      send()
      gates(0).waitUntilReached()
      // Renewing the lease doesn't start the lag again.
      eventually(store.calls { case Call.Renew => } > 0, true)
      eventually(lag >= 500.millis, true)
      val sent = System.currentTimeMillis()
      send()
      send()
      val last = System.currentTimeMillis()
      eventually(since(last) >= 500.millis, true)
      assert(lag >= 1.second)
      // The second event came while the first one was handled, and the third one was there when the second one started.
      gates.zip(gates.tail).foreach { (gate, next) =>
        gate.open()
        next.waitUntilReached()
        val late = lag
        assert(late >= 250.millis && late <= since(sent), late)
      }
      eventually(others.distinct, List(Duration.Zero))
      gates(2).open()
      eventually(isIdle, true)
    }
  }

  test("a policy that waits for a retry is late, and one that gave up isn't until its event is replayed, which starts its lag again") {
    val (store, gates) = (newStore(), List.fill(2)(new Gate))
    val couriers       = Runtime.withLease(longLease)(
      Couriers,
      store,
      FakeCarrier(n => if (n <= 2) throw new IOException("the carrier is closed") else gates(n - 3).pass())
    )
    def lag            = couriers.lag(Courier)
    useRuntimes(couriers) {
      couriers.send(Parcel("a", Parcel.Command.Send(deadline = hour)))
      eventually(store.calls { case Call.Finish(0) => } == 1 && store.isIdle && lag >= 500.millis, true)
      store.endHour()
      eventually(couriers.deadLetters.size, 1)
      assertEquals(lag, Duration.Zero)
      couriers.send(Parcel("a", Parcel.Command.Send(deadline = hour)))
      gates(0).waitUntilReached()
      eventually(lag >= 500.millis, true)
      val replay = System.currentTimeMillis()
      assertEquals(couriers.deadLetters.map(couriers.replay), List(true))
      gates(0).open()
      gates(1).waitUntilReached()
      val late   = lag
      assert(late <= since(replay), late)
      gates(1).open()
      eventually(lag, Duration.Zero)
    }
  }

  test("an aggregate is late by the age of its oldest scheduled command that is due, however many there are, and not by those for later") {
    val (store, read)   = (newStore(), new Gate)
    val (first, second) = (new Gate, new Gate)
    val sender          = Runtime(Alarms, store.node()).tap(_.close())
    def lag             = sender.lag(Alarm)
    store.before = {
      case Call.Read => read.pass()
      case Call.Get  => if (first.isReached) second.pass() else first.pass()
    }
    val alarms          = Runtime.withLease(longLease)(Alarms, store)
    useRuntimes(alarms) {
      def set(after: puredomain.Duration): Unit = sender.send(Alarm("a", Alarm.Command.Set(early = false, after)), "ann")
      set(hour)
      assertEquals(lag, Duration.Zero)
      set(puredomain.second(1))
      eventually(lag > Duration.Zero, true)
      // A runtime reads 100 of them at a time.
      Runtime(Model(Alarm, SetAll), store.node()).tap(_.close()).send(SetAll("a", 100, "bob"))
      val last                                  = System.currentTimeMillis()
      read.waitUntilReached()
      eventually(lag >= 500.millis, true)
      read.open()
      first.waitUntilReached()
      assert(lag >= 500.millis)
      eventually(since(last) >= 500.millis, true)
      first.open()
      second.waitUntilReached()
      assert(lag >= 250.millis)
      second.open()
      eventually((lag, sender.read(Rings("a"))), (Duration.Zero, "ann" :: List.fill(100)("bob")))
    }
  }

  test("a view is late by the age of the event that it hasn't folded, and not by that of the older events that it reads before it") {
    val store                                                                                  = newStore()
    val yesterday                                                                              = () => System.currentTimeMillis() - 1.day.toMillis
    // The view doesn't match these events, and reads 100 of them at a time.
    def spend[W <: Subscriber](runtime: Runtime[? <: Model[Points.type, W]], count: Int): Unit =
      (1 to count).foreach(_ => Abort(runtime.send(Points("ann", Spend(1)))): Unit)
    def holdPart(part: Int): Gate                                                              = {
      val gate  = new Gate
      def folds = store.calls { case Call.Finish(_) | Call.Write => }
      val done  = folds
      store.before = { case Call.Finish(_) | Call.Write if folds == done + part => gate.pass() }
      gate
    }
    val before                                                                                 = Runtime.withClock(yesterday)(RebuildSpec.NoView, store.node()).tap(_.close())
    before.send(Points("ann", Earn(1000))): Unit
    spend(before, 101)
    val (start, rebuild)                                                                       = (System.currentTimeMillis(), holdPart(2))
    val runtime                                                                                = Runtime.withLease(longLease)(RebuildSpec.First, store)
    def lag                                                                                    = runtime.lag(Earnings)
    useRuntimes(runtime) {
      rebuild.waitUntilReached()
      assert(lag <= since(start), lag)
      rebuild.open()
      eventually(Try(runtime.read(Earnings("ann"))).toOption, Some(1000))
      assertEquals(lag, Duration.Zero)
      val older        = Runtime.withClock(yesterday)(RebuildSpec.First, store.node()).tap(_.close())
      val sender       = Runtime(RebuildSpec.First, store.node()).tap(_.close())
      spend(older, 100)
      val (sent, turn) = (System.currentTimeMillis(), holdPart(2))
      sender.send(Points("ann", Earn(1))): Unit
      turn.waitUntilReached()
      eventually(lag >= 100.millis, true)
      assert(lag <= since(sent), lag)
      turn.open()
      eventually((lag, runtime.read(Earnings("ann"))), (Duration.Zero, 1001))
    }
  }
}

object LagSpec {
  object Courier extends puredomain.Policy(Carrier) {
    override val retries = Retries(attempts = 2, first = puredomain.hour(1), max = puredomain.hour(1))
    val on               = Shipping.on
  }
  val Couriers = Model(Parcel)(Courier)

  object SetAll extends Transaction(Alarm) {
    case class Command(id: String, times: Int, by: String)

    type Error = Nothing
    type Reply = Unit

    def handle(command: Command) =
      (1 to command.times).foreach(_ => Alarm(command.id).handle(Alarm.Command.Set(early = false), command.by))
  }
}
