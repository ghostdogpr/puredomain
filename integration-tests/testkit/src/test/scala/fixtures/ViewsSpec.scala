package fixtures

import crucible.{Model, View}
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

  test("a view that throws fails the test that sends the command") {
    val runtime = TestRuntime(Model(Task)(Tally))
    assertEquals(intercept[IllegalStateException](runtime.send(Task("a", Task.Command.Add))).getMessage, "a broken tally")
  }

  test("a runtime can't read a view that its model doesn't list") {
    assertEquals(
      compileErrors("""TestRuntime(Jobs).read(Earnings("ann"))""").linesIterator.take(1).toList,
      List("error: Earnings isn't listed by the model of this runtime. Add it to the model.")
    )
  }

  test("a runtime fails when a view reads the events of an aggregate that its model doesn't list, naming each") {
    assertNoDiff(
      intercept[IllegalArgumentException](TestRuntime(Model(Referral)(Earnings, Activity))).getMessage,
      """|Earnings reads events from Points. Add Points to this model.
         |Activity reads events from Points. Add Points to this model.
         |Activity reads events from Card. Add Card to this model.
         |""".stripMargin
    )
  }

  test("a runtime fails when a view has a version but reads an aggregate without a history, or when its version is below 1") {
    assertNoDiff(
      intercept[IllegalArgumentException](TestRuntime(Model(Points, Referral, Card)(Raised, Zero))).getMessage,
      """|Raised can't have version 2: it reads Referral, which keeps no history. Only views of EventSourced aggregates can be rebuilt.
         |Raised can't have version 2: it reads Card, which keeps no history. Only views of EventSourced aggregates can be rebuilt.
         |Zero can't have version 0: the first version is 1.
         |""".stripMargin
    )
  }

  test("a view that the model's type allows but the runtime doesn't hold is reported when it is read") {
    def loyalty(full: Boolean) = Model(Points, Referral, Card)(if (full) Activity else Earnings)
    val runtime                = TestRuntime(loyalty(full = false))
    assertEquals(intercept[IllegalArgumentException](runtime.read(Activity("ann"))).getMessage, "Activity isn't listed by the model.")
  }
}

object Raised extends View[String, List[String]] {
  override val version = 2
  def initial          = Nil
  val on               = Activity.on
}

object Zero extends View[String, Int] {
  override val version = 0
  def initial          = 0
  val on               = Earnings.on
}
