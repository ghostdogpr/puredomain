package app

import java.util.concurrent.atomic.AtomicInteger

import scala.util.chaining.*

import fixtures.{Card, Points}

import puredomain.*
import puredomain.runtime.{Abort, Runtime}

class StorageNamesSpec extends RuntimeSuite with InMemory {
  import StorageNamesSpec.*

  test("renamed aggregates and transactions reuse history and saved replies and rejections") {
    val store  = newStore()
    val before = Runtime(Gifts, store.node()).tap(_.close())
    assertEquals(Abort(before.send(Give("ann", "bob"), id = "gift")), Left(Points.NotEnough(0)))
    assertEquals(before.send(Points("ann", Points.Command.Earn(5)), id = "first"), 5)

    val after = Runtime(Model(Credits, Donate), store)
    useRuntimes(after) {
      assertEquals(after.send(Credits("ann", Credits.Command.Earn(2))), 7)
      assertEquals(after.send(Credits("ann", Credits.Command.Earn(5)), id = "first"), 5)
      assertEquals(Abort(after.send(Donate("ann", "bob"), id = "gift")), Left(Credits.NotEnough(0)))
      assertEquals(Abort(after.send(Donate("ann", "bob"))), Right(6))
    }
  }

  test("a renamed state machine resumes in the stored state") {
    val store  = newStore()
    val before = Runtime(Model(Card), store.node()).tap(_.close())
    assertEquals(Abort(before.send(Card("ann", Card.Command.Block("lost")))), Right(()))
    val after  = Runtime(Model(Pass), store)
    useRuntimes(after) {
      assertEquals(Abort(after.send(Pass("ann", Card.Command.Unblock))), Right(()))
      assertEquals(Abort(before.send(Card("ann", Card.Command.Block("expired")))), Right(()))
    }
  }

  test("renamed objects finish the original policy, view and scheduled command") {
    val store   = newStore()
    val calls   = new AtomicInteger
    val carrier = new Carrier {
      def ship(parcel: String)(using CallKey): Unit = calls.incrementAndGet(): Unit
    }
    // Leave all the work for the new runtime.
    val before  = Runtime(Model(Parcel)(Tracking, Shipping), store.node(), carrier).tap(_.close())
    before.send(Parcel("a", Parcel.Command.Send(0.seconds)))
    val after   = Runtime(Model(Package)(Timeline, Dispatch), store, carrier)
    useRuntimes(after) {
      eventually(after.read(Timeline("a")), List("Sent", "Delayed"))
      eventually(calls.get(), 1)
      assertEquals(before.read(Tracking("a")), List("Sent", "Delayed"))
    }
  }
}

object StorageNamesSpec {
  object Credits extends EventSourced[String, Unit] {
    override val storageName = "Points"
    type State = Points.State
    type Event = Points.Event
    case class NotEnough(balance: Int)
    enum Command[+E, +A] {
      case Earn(points: Int)  extends Command[Nothing, Int]
      case Spend(points: Int) extends Command[NotEnough, Int]
    }
    def initial = Points.initial
    def evolve(state: State, event: Event)                 = Points.evolve(state, event)
    def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
      case Command.Earn(points)  =>
        emit(Points.Event.Earned(points))
        state.balance
      case Command.Spend(points) =>
        ensure(state.balance >= points, NotEnough(state.balance))
        emit(Points.Event.Spent(points))
        state.balance
    }
  }

  object Donate extends Transaction(Credits) {
    override val storageName = "Give"
    case class Command(from: String, to: String)
    type Error = Credits.NotEnough
    type Reply = Int
    def handle(command: Command) = {
      Credits(command.to).handle(Credits.Command.Earn(1)): Unit
      Credits(command.from).handle(Credits.Command.Spend(1))
    }
  }

  object Pass extends StateMachine[String, Unit] {
    override val storageName = "Card"
    type State   = Card.State
    type Command = Card.Command
    type Event   = Card.Event
    val machine = states(Card.State.Active) {
      case Card.State.Active     => {
        case Card.Command.Block(reason) =>
          emit(Card.Event.Blocked(reason))
          Card.State.Blocked(reason)
      }
      case Card.State.Blocked(_) => { case Card.Command.Unblock => Card.State.Active }
    }
  }

  object Package extends Aggregate[String, Unit] {
    override val storageName = "Parcel"
    type State           = Unit
    type Event           = Parcel.Event
    type Command[+E, +A] = Parcel.Command[E, A]
    def initial                                            = ()
    def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
      case Parcel.Command.Send(deadline) =>
        schedule(deadline)(Parcel.Command.Delay)
        emit(Parcel.Event.Sent)
      case Parcel.Command.Delay          => emit(Parcel.Event.Delayed)
    }
  }

  object Timeline extends View[String, List[String]] {
    override val storageName = "Tracking"
    def initial              = Nil
    val on                   = from(Package) { case (id, event) => update(id)(_ :+ event.toString) }
  }

  object Dispatch extends Policy(Carrier) {
    override val storageName = "Shipping"
    val on                   = from(Package) { case (id, Parcel.Event.Sent) => Carrier.ship(id) }
  }
}
