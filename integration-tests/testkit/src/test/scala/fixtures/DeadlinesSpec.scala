package fixtures

import crucible.*
import crucible.testkit.*

class DeadlinesSpec extends munit.FunSuite {
  import Reminder.Command.Start

  test("a scheduled command is sent when its time comes, and not before") {
    val runtime = TestRuntime(Model[Unit](Booking))
    runtime.send(Booking("ann", Booking.Command.Request(7)))
    runtime.advance(9.minutes)
    assertEquals(runtime.state(Booking, "ann"), Booking.State.Requested(7))
    runtime.advance(1.minute)
    assertEquals(runtime.state(Booking, "ann"), Booking.State.Refused("expired"))
  }

  test("a scheduled command has the context of the command that scheduled it, and can schedule another, each at its time") {
    val runtime = TestRuntime(Reminders)
    runtime.send(Reminder("tea", Start(1.day)), "ann")
    runtime.advance(2.days)
    assertEquals(runtime.state(Reminder, "tea").reminded, List("ann", "ann"))
    runtime.advance(10.days)
    assertEquals(runtime.state(Reminder, "tea").reminded, List("ann", "ann", "ann"))
  }

  test("a rejected command schedules nothing, even a command scheduled before the rejection") {
    val runtime = TestRuntime(Reminders)
    runtime.send(Reminder("tea", Start(1.day)), "ann")
    assertEquals(runtime.send(Reminder("tea", Start(1.day)), "bob"), Left(Reminder.AlreadyStarted))
    runtime.advance(1.day)
    assertEquals(runtime.state(Reminder, "tea").reminded, List("ann"))
  }

  test("commands are sent in the order of their times, and views fold their events") {
    val runtime = TestRuntime(Reminders)
    runtime.send(Reminder("tea", Start(3.days)), "ann")
    runtime.send(Reminder("mug", Start(1.day)), "ann")
    runtime.advance(3.days)
    assertEquals(runtime.read(Reminded("ann")), List("mug", "mug", "tea", "mug"))
  }

  test("a command scheduled in many centuries leaves the others of its instance to be sent") {
    val runtime = TestRuntime(Alarms)
    runtime.send(Alarm("tea", Alarm.Command.Ring(Int.MaxValue.days)))
    runtime.send(Alarm("tea", Alarm.Command.Ring(1.day)))
    runtime.advance(400.days)
    assertEquals(runtime.state(Alarm, "tea").rings, 1)
  }

  test("commands that are always due don't hold back a policy that is due too") {
    val runtime = TestRuntime(Alarms)
    runtime.send(Alarm("tea", Alarm.Command.Repeat))
    // It would give up after 100.
    assertEquals(runtime.state(Alarm, "tea"), Alarm.State(rings = 1, isOn = false))
  }

  test("a command scheduled after no duration, or a negative one, is sent before send returns") {
    val runtime = TestRuntime(Reminders)
    runtime.send(Reminder("tea", Start(0.seconds)), "ann")
    assertEquals(runtime.read(Reminded("ann")), List("tea"))
    runtime.send(Reminder("mug", Start((-1).hour)), "ann")
    assertEquals(runtime.read(Reminded("ann")), List("tea", "mug"))
  }
}

/**
  * An alarm that rings later, or again and again at once, until it is stopped or gives up.
  */
object Alarm extends Aggregate[String, Unit] {
  final case class State(rings: Int, isOn: Boolean) {
    def ring: State = copy(rings = rings + 1)
    def stop: State = copy(isOn = false)
  }

  enum Event {
    case Repeated
  }

  enum Command[+E, +A] {
    case Ring(after: Duration) extends Command[Nothing, Unit]
    case Rung                  extends Command[Nothing, Unit]
    case Repeat                extends Command[Nothing, Unit]
    case Again                 extends Command[Nothing, Unit]
    case Stop                  extends Command[Nothing, Unit]
  }

  def initial: State = State(rings = 0, isOn = true)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Ring(after) => schedule(after)(Command.Rung)
    case Command.Rung        => update(_.ring)
    case Command.Repeat      =>
      emit(Event.Repeated)
      schedule(0.seconds)(Command.Again)
    case Command.Again       =>
      if (state.isOn && state.rings < 100) {
        update(_.ring)
        schedule(0.seconds)(Command.Again)
      }
    case Command.Stop        => update(_.stop)
  }
}

object Silence extends Policy[Unit] {
  val on = from(Alarm) { case (alarm, Alarm.Event.Repeated) => send(Alarm(alarm, Alarm.Command.Stop)) }
}

val Alarms = Model[Unit](Alarm)(Silence)
