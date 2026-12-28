package fixtures

import java.time.Instant

import puredomain.*
import puredomain.testkit.*

class DeadlinesSpec extends munit.FunSuite {
  import Reminder.Command.Start

  test("a scheduled command is sent when its time comes, and not before") {
    val runtime = TestRuntime(Model(Booking))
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
    runtime.send(Alarm("tea", Alarm.Command.Ring(runtime.now + Int.MaxValue.days)))
    runtime.send(Alarm("tea", Alarm.Command.Ring(Instant.MAX)))
    runtime.send(Alarm("tea", Alarm.Command.Ring(runtime.now + 1.day)))
    runtime.advance(400.days)
    assertEquals(runtime.state(Alarm, "tea").rings, 1)
  }

  test("commands that are always due don't hold back a policy that is due too") {
    val runtime = TestRuntime(Alarms)
    runtime.send(Alarm("tea", Alarm.Command.Repeat))
    // Without the stop, it gives up after 100 rings.
    assertEquals(runtime.state(Alarm, "tea"), Alarm.State(rings = 1, isOn = false))
  }

  test("a command scheduled after no duration, or a negative one, is sent before send returns") {
    val runtime = TestRuntime(Reminders)
    runtime.send(Reminder("tea", Start(0.seconds)), "ann")
    assertEquals(runtime.read(Reminded("ann")), List("tea"))
    runtime.send(Reminder("mug", Start((-1).hour)), "ann")
    assertEquals(runtime.read(Reminded("ann")), List("tea", "mug"))
  }

  test("a command scheduled at a time is never sent before it, even by a part of a millisecond, and is sent at once if it has passed") {
    val runtime                            = TestRuntime(Alarms)
    val noon                               = runtime.now + 12.hours
    def rings(alarm: String)               = runtime.state(Alarm, alarm).rings
    def ringAt(alarm: String, at: Instant) = runtime.send(Alarm(alarm, Alarm.Command.Ring(at)))
    ringAt("tea", noon)
    ringAt("mug", noon.plusNanos(1))
    runtime.advance(11.hours)
    assertEquals((rings("tea"), rings("mug")), (0, 0))
    runtime.advance(1.hour)
    assertEquals((rings("tea"), rings("mug")), (1, 0))
    runtime.advance(1.second)
    assertEquals(rings("mug"), 1)
    ringAt("cup", noon)
    assertEquals(rings("cup"), 1)
    ringAt("jar", Instant.MIN)
    assertEquals(rings("jar"), 1)
  }

  test("a scheduled command that throws fails the test that advances to its time") {
    val runtime = TestRuntime(Alarms)
    runtime.send(Alarm("tea", Alarm.Command.Overload))
    assertEquals(intercept[IllegalStateException](runtime.advance(1.hour)).getMessage, "a burnt fuse")
  }
}

// Rings later, or again and again at once, until it is stopped or gives up. It breaks an hour after an overload.
object Alarm extends Aggregate[String, Unit] {
  final case class State(rings: Int, isOn: Boolean) {
    def ring: State = copy(rings = rings + 1)
    def stop: State = copy(isOn = false)
  }

  enum Event {
    case Repeated
  }

  enum Command[+E, +A] {
    case Ring(at: Instant) extends Command[Nothing, Unit]
    case Rung              extends Command[Nothing, Unit]
    case Repeat            extends Command[Nothing, Unit]
    case Again             extends Command[Nothing, Unit]
    case Stop              extends Command[Nothing, Unit]
    case Overload          extends Command[Nothing, Unit]
    case Burn              extends Command[Nothing, Unit]
  }

  def initial: State = State(rings = 0, isOn = true)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Ring(at) => schedule(at)(Command.Rung)
    case Command.Rung     => update(_.ring)
    case Command.Repeat   =>
      emit(Event.Repeated)
      schedule(0.seconds)(Command.Again)
    case Command.Again    =>
      if (state.isOn && state.rings < 100) {
        update(_.ring)
        schedule(0.seconds)(Command.Again)
      }
    case Command.Stop     => update(_.stop)
    case Command.Overload => schedule(1.hour)(Command.Burn)
    case Command.Burn     => throw new IllegalStateException("a burnt fuse")
  }
}

object Silence extends Policy(Alarm) {
  val on = from(Alarm) { case (alarm, Alarm.Event.Repeated) => send(Alarm(alarm, Alarm.Command.Stop)) }
}

val Alarms = Model(Alarm)(Silence)
