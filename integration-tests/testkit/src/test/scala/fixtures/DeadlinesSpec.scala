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

  test("a command scheduled after no duration, or a negative one, is sent before send returns") {
    val runtime = TestRuntime(Reminders)
    runtime.send(Reminder("tea", Start(0.seconds)), "ann")
    assertEquals(runtime.read(Reminded("ann")), List("tea"))
    runtime.send(Reminder("mug", Start((-1).hour)), "ann")
    assertEquals(runtime.read(Reminded("ann")), List("tea", "mug"))
  }
}
