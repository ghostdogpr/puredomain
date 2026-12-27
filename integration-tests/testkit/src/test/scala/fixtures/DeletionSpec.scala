package fixtures

import puredomain.*
import puredomain.testkit.*

class DeletionSpec extends munit.FunSuite {
  import Account.Command.{Deposit, Withdraw}

  private val (alice, bob) = (AccountId("alice"), AccountId("bob"))

  test("a deleted instance starts again from its initial state, and the views and the other instances stay as they are") {
    val runtime = TestRuntime(Loyalty)
    List("ann", "bob").foreach { member =>
      runtime.send(Points(member, Points.Command.Earn(5)))
      runtime.send(Referral(member, Referral.Command.Refer(List("carl"))))
    }
    runtime.delete(Points, "ann")
    runtime.delete(Referral, "ann")
    assertEquals((runtime.state(Points, "ann"), runtime.state(Points, "bob")), (Points.initial, Points.State(5)))
    assertEquals((runtime.state(Referral, "ann"), runtime.state(Referral, "bob")), (Referral.initial, Referral.State(List("carl"))))
    assertEquals(runtime.read(Activity("ann")), List("earned 5", "referred carl"))
    assertEquals(runtime.send(Points("ann", Points.Command.Earn(3))), Right(3))
    assertEquals(runtime.send(Referral("ann", Referral.Command.Refer(List("carl")))), Right(()))
    assertEquals(runtime.read(Activity("ann")), List("earned 5", "referred carl", "earned 3", "referred carl"))
  }

  test("the commands that a deleted instance scheduled aren't sent, and it can schedule others") {
    val runtime = TestRuntime(Reminders)
    List("tea", "mug").foreach(about => runtime.send(Reminder(about, Reminder.Command.Start(1.day)), "ann"))
    runtime.delete(Reminder, "tea")
    runtime.advance(1.day)
    assertEquals(List("tea", "mug").map(runtime.state(Reminder, _).reminded), List(Nil, List("ann")))
    runtime.send(Reminder("tea", Reminder.Command.Start(1.day)), "bob")
    runtime.advance(1.day)
    assertEquals(runtime.state(Reminder, "tea").reminded, List("bob"))
  }

  test("a command id that was used for a deleted instance is new again, and not those of transactions and of other instances") {
    val runtime = TestRuntime(Banking)
    val pay     = Transfer(alice, bob, 4)
    List(alice, bob).foreach(id => assertEquals(runtime.send(Account(id, Deposit(10)), id = "1"), Right(10)))
    assertEquals(runtime.send(pay, id = "1"), Right(6))
    runtime.delete(Account, alice)
    assertEquals(runtime.send(pay, id = "1"), Right(6))
    assertEquals(runtime.send(Account(bob, Deposit(10)), id = "1"), Right(10))
    assertEquals(runtime.send(Account(alice, Withdraw(1)), id = "1"), Left(Account.Insufficient(alice, 0)))
    assertEquals(List(alice, bob).map(runtime.state(Account, _).balance), List(0, 14))
  }
}
