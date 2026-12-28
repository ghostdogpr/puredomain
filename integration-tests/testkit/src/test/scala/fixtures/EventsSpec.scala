package fixtures

import puredomain.{EventSourced, Model}
import puredomain.testkit.*

class EventsSpec extends munit.FunSuite {

  test("the views fold the events of a command right after it, in the order it emitted them") {
    val runtime = TestRuntime(Loyalty)
    runtime.send(Referral("ann", Referral.Command.Refer(List("bob", "cy"))))
    assertEquals(runtime.read(Activity("ann")), List("referred bob", "referred cy"))
    runtime.send(Referral("ann", Referral.Command.Refer(List("dan"))))
    assertEquals(runtime.read(Activity("ann")), List("referred bob", "referred cy", "referred dan"))
  }

  test("a state machine emits events in its transitions") {
    val runtime = TestRuntime(Loyalty)
    assertEquals(runtime.send(Card("ann", Card.Command.Block("lost"))), Right(()))
    assertEquals(runtime.read(Activity("ann")), List("blocked: lost"))
  }

  test("a rejected command emits nothing, even an event emitted before the rejection") {
    val runtime = TestRuntime(Loyalty)
    runtime.send(Points("ann", Points.Command.Earn(5)))
    assertEquals(runtime.send(Points("ann", Points.Command.Spend(8))), Left(Points.NotEnough(5)))
    assertEquals(runtime.read(Activity("ann")), List("earned 5"))
    assertEquals(runtime.state(Points, "ann"), Points.State(5))
  }

  test("an event-sourced aggregate's state is the one its events leave, and a command reads the events it emitted") {
    val runtime = TestRuntime(Loyalty)
    assertEquals(runtime.send(Points("ann", Points.Command.Earn(5))), Right(5))
    assertEquals(runtime.send(Points("ann", Points.Command.Spend(2))), Right(3))
    assertEquals(runtime.state(Points, "ann"), Points.State(3))
  }

  test("a runtime fails when an event-sourced aggregate saves its state after less than one event, with its other problems") {
    assertNoDiff(
      intercept[IllegalArgumentException](TestRuntime(Model(Never)(Earnings))).getMessage,
      """|Earnings reads events from Points. Add Points to this model.
         |Never's snapshotEvery is 0, and must be at least 1.
         |""".stripMargin
    )
  }
}

object Never extends EventSourced[String, Unit] {
  type State = Int
  enum Command[+E, +A] { case Tick extends Command[Nothing, Unit] }

  override val snapshotEvery = 0

  def initial: State                                     = 0
  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match { case Command.Tick => () }
  def evolve(state: State, event: Event): State          = state
}
