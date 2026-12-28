package app

import java.io.IOException

import scala.util.chaining.*

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker}
import fixtures.*

import puredomain.*
import puredomain.runtime.*

abstract class SnapshotsSpec extends RuntimeSuite {
  import SnapshotsSpec.*
  import WatchedStore.{isOfSnapshot, Call}

  // What a new runtime replies, and how many entries of the history it reads for it. It is closed, so it saves nothing.
  private def load(node: WatchedStore): (Int, Int) = {
    val before = node.entries
    val total  = Runtime(Meters, node).tap(_.close()).query(Meter.total("a"))
    (total, node.entries - before)
  }

  private def add(meters: Runtime[Meters.type], values: Int*): Unit = values.foreach(value => meters.send(Meter("a", Meter.Command.Add(List(value)))))

  private def saves(node: WatchedStore): Int = node.calls { case Call.Snapshot => }

  test("a new runtime loads an instance from its snapshot and the events after it, once enough events were emitted") {
    val (store, node) = (newStore(), newStore())
    val reader        = store.node()
    val meters        = Runtime(Meters, store)
    useRuntimes(meters) {
      add(meters, 1, 2)
      // It counts the events, and this command emits nine.
      meters.send(Meter("a", Meter.Command.Add(List.fill(9)(1))))
      eventually(load(reader), (12, 0))
      add(meters, 3)
      assertEquals(load(reader), (15, 1))
    }
    val loyalty       = Runtime(RebuildSpec.NoView, node)
    def earn()        = loyalty.send(Points("ann", Points.Command.Earn(1)))
    useRuntimes(loyalty) {
      (1 to 99).foreach(_ => earn(): Unit)
      assertEquals(saves(node), 0)
      assertEquals(earn(), 100)
      eventually(saves(node), 1)
    }
  }

  test("a snapshot that a new form of the state can't read is ignored, and replaced after a query") {
    val store  = newStore()
    val reader = store.node()
    val older  = {
      given JsonValueCodec[Meter.State] = JsonCodecMaker.make(CodecMakerConfig.withFieldNameMapper(JsonCodecMaker.EnforcePascalCase))
      Runtime(Meters, store)(using Formats.derived)
    }
    useRuntimes(older) {
      add(older, 1 to 10*)
      eventually(store.texts.count(_.contains("Total")), 1)
    }
    assertEquals(load(reader), (55, 10))
    val newer  = Runtime(Meters, store.node())
    useRuntimes(newer) {
      assertEquals(newer.query(Meter.total("a")), 55)
      eventually(load(reader), (55, 0))
    }
  }

  test("a slow snapshot or one that fails holds back no command, and is only tried again after more events") {
    for (isSlow <- List(true, false)) {
      val (store, gate) = (newStore(), new Gate)
      val reader        = store.node()
      val meters        = Runtime(Meters, store)
      if (!isSlow) gate.open()
      store.before = {
        case Call.Snapshot =>
          gate.pass()
          if (!isSlow) throw new IOException("connection refused")
      }
      useRuntimes(meters) {
        add(meters, 1 to 10*)
        gate.waitUntilReached()
        // Several intervals pass while the slow one waits, and less than one after the failure.
        add(meters, List.fill(if (isSlow) 30 else 9)(0)*)
        assertEquals(meters.query(Meter.total("a")), 55)
        assertEquals(saves(store), 1)
        store.before = PartialFunction.empty
        gate.open()
        eventually(
          {
            add(meters, 0)
            val (total, entries) = load(reader)
            (total, entries < 10)
          },
          (55, true)
        )
      }
    }
  }

  test("a deletion removes the snapshot, and one that is saved later doesn't bring the state back") {
    def traces(store: WatchedStore) = store.texts.count(_.contains("total"))
    for (isBeforeWrite <- List(true, false)) {
      val store         = newStore()
      val (other, slow) = (Runtime(Meters, store), store.node())
      val late          = Runtime(Meters, slow)
      useRuntimes(other) {
        add(other, 1 to 10*)
        eventually(traces(store), 1)
        useRuntimes(late) {
          add(late, 1 to 9*)
          val gate = new Gate
          // The save waits until its runtime closes, before it reads the last snapshot or before its write.
          if (isBeforeWrite) slow.before = { case Call.Snapshot => gate.passInterrupted() }
          else slow.beforeGet = keys => if (keys.exists(isOfSnapshot)) gate.passInterrupted()
          add(late, 10)
          gate.waitUntilReached()
          other.delete(Meter, "a")
          assertEquals(traces(store), 0)
        }
        assertEquals(traces(store), 0)
        assertEquals(load(store.node()), (0, 1))
      }
    }
  }
}

object SnapshotsSpec {
  object Meter extends EventSourced[String, Unit] {
    final case class State(total: Int) {
      def add(value: Int): State = State(total + value)
    }

    type Event = Int

    enum Command[+E, +A] {
      case Add(values: List[Int]) extends Command[Nothing, Unit]
    }

    override val snapshotEvery = 10

    def initial: State = State(0)

    def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
      case Command.Add(values) => values.foreach(value => emit(value))
    }

    def evolve(state: State, event: Event): State = state.add(event)

    def total(id: Id): Query[Nothing, Int] = query(id)(state.total)
  }

  val Meters = Model(Meter)
}
