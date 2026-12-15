package fixtures

import crucible.testkit.*

class EventsSpec extends munit.FunSuite {

  test("the views fold the events of a command right after it, in the order it emitted them") {
    val runtime = TestRuntime(Loyalty)
    runtime.send(Referral("ann", Referral.Command.Refer(List("bob", "cy"))))
    assertEquals(runtime.read(Activity("ann")), List("referred bob", "referred cy"))
    runtime.send(Referral("ann", Referral.Command.Refer(List("dan"))))
    assertEquals(runtime.read(Activity("ann")), List("referred bob", "referred cy", "referred dan"))
  }

  test("a state machine emits events in its transitions, and its graph shows only the transitions") {
    val runtime = TestRuntime(Loyalty)
    assertEquals(runtime.send(Card("ann", Card.Command.Block("lost"))), Right(()))
    assertEquals(runtime.read(Activity("ann")), List("blocked: lost"))
    assert(Card.mermaid.linesIterator.contains("  Active --> Blocked : Block"))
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
}
