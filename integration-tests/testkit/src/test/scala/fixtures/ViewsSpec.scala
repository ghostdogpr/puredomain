package fixtures

import crucible.testkit.*

class ViewsSpec extends munit.FunSuite {

  test("a key that no event changed has the view's initial value") {
    assertEquals(TestRuntime(Loyalty).read(Earnings("ann")), 0)
  }

  test("a view ignores the events that it doesn't match") {
    val runtime = TestRuntime(Loyalty)
    runtime.send(Points("ann", Points.Command.Earn(5)))
    runtime.send(Points("ann", Points.Command.Spend(2)))
    assertEquals(runtime.read(Earnings("ann")), 5)
  }

  test("an event can change several keys") {
    val runtime = TestRuntime(Loyalty)
    runtime.send(Referral("ann", Referral.Command.Refer(List("bob"))))
    assertEquals(runtime.read(Activity("ann")), List("referred bob"))
    assertEquals(runtime.read(Activity("bob")), List("referred by ann"))
  }

  test("when several folds match an event, only the first one folds it") {
    val runtime = TestRuntime(Loyalty)
    runtime.send(Points("ann", Points.Command.Earn(5)))
    assertEquals(runtime.read(LastChange("ann")), "earned 5")
    runtime.send(Points("ann", Points.Command.Spend(2)))
    assertEquals(runtime.read(LastChange("ann")), "changed")
  }

  test("a view whose aggregates are all event-sourced is rebuilt from their history") {
    val runtime = TestRuntime(Loyalty)
    runtime.send(Points("ann", Points.Command.Earn(5)))
    runtime.send(Points("bob", Points.Command.Earn(1)))
    runtime.send(Points("ann", Points.Command.Earn(2)))
    assertEquals(runtime.rebuild(Earnings), Right(()))
    assertEquals(runtime.read(Earnings("ann")), 7)
    assertEquals(runtime.read(Earnings("bob")), 1)
  }

  test("a view can't be rebuilt when one of its aggregates keeps no history") {
    assertEquals(
      TestRuntime(Loyalty).rebuild(Activity),
      Left("Activity can't be rebuilt: Referral keeps no history, since it isn't event-sourced.")
    )
  }

  test("a runtime can't read or rebuild a view that its model doesn't list") {
    assertNoDiff(
      compileErrors("""TestRuntime(Jobs).read(Earnings("ann"))"""),
      """|error:
         |Found:    crucible.View.Entry[fixtures.Earnings.type]
         |Required: crucible.View.Entry[Nothing & crucible.View[?, ?]]
         |TestRuntime(Jobs).read(Earnings("ann"))
         |                               ^
         |""".stripMargin
    )
    assertNoDiff(
      compileErrors("""TestRuntime(Jobs).rebuild(Earnings)"""),
      """|error:
         |Found:    fixtures.Earnings.type
         |Required: Nothing & crucible.View[?, ?]
         |TestRuntime(Jobs).rebuild(Earnings)
         |                          ^
         |""".stripMargin
    )
  }

  test("a runtime fails when a view reads the events of an aggregate that its model doesn't list, naming each") {
    assertNoDiff(
      intercept[AssertionError](TestRuntime(crucible.Model[Unit](Referral)(Earnings, Activity))).getMessage,
      """|Earnings reads events from Points. Add Points to this model.
         |Activity reads events from Points. Add Points to this model.
         |Activity reads events from Card. Add Card to this model.
         |""".stripMargin
    )
  }

  test("a view that the model's type allows but the runtime doesn't hold is reported when it is read or rebuilt") {
    def loyalty(full: Boolean) = crucible.Model[Unit](Points, Referral, Card)(if (full) Activity else Earnings)
    val runtime                = TestRuntime(loyalty(full = false))
    assertEquals(intercept[AssertionError](runtime.read(Activity("ann"))).getMessage, "Activity isn't listed by the model.")
    assertEquals(intercept[AssertionError](runtime.rebuild(Activity)).getMessage, "Activity isn't listed by the model.")
  }
}
