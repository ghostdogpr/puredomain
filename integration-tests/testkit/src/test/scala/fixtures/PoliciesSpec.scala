package fixtures

import scala.collection.mutable

import crucible.CallContext
import crucible.testkit.*

class PoliciesSpec extends munit.FunSuite {

  final private class FakePayments(answer: Answer) extends Payments {
    val charged                                            = mutable.ListBuffer.empty[String]
    def charge(booking: String)(using CallContext): Answer = {
      charged += booking
      answer
    }
  }

  final private class FakeMail extends Mail {
    val written                                                  = mutable.ListBuffer.empty[(String, String)]
    def write(to: String, text: String)(using CallContext): Unit = written += ((to, text))
  }

  test("a policy reacts to the events of two aggregates, calls its capabilities and sends commands that are decided before send returns") {
    val mail    = new FakeMail
    val runtime = TestRuntime(Cinema, mail, FakePayments(Answer.Accepted("p-1")))
    assertEquals(runtime.send(Booking("ann", Booking.Command.Request(7))), Right(()))
    assertEquals(runtime.state(Seat, 7), Seat.State(Some("ann")))
    assertEquals(runtime.state(Booking, "ann"), Booking.State.Confirmed("p-1"))
    assertEquals(mail.written.toList, List("ann" -> "confirmed"))
  }

  test("each call of a policy has its own key, which is the same each time a test runs") {
    def keys(): List[String] = {
      val keys      = mutable.ListBuffer.empty[String]
      val transfers = new Transfers {
        def transfer(to: String, amount: Int)(using call: CallContext): String = {
          keys += call.key
          s"t-$to"
        }
      }
      val notices   = new Notices { def tell(to: String, text: String)(using call: CallContext): Unit = keys += call.key }
      val runtime   = TestRuntime(Refunding, transfers, notices)
      runtime.send(Refund("ann", Refund.Command.Ask(10)))
      runtime.send(Refund("bob", Refund.Command.Ask(20)))
      keys.toList
    }
    assertEquals(keys(), List("Refunds/1/0", "Refunds/1/2", "Refunds/2/0", "Refunds/2/2"))
    assertEquals(keys(), keys())
  }

  test("a policy sees the rejection of a command it sends") {
    val runtime = TestRuntime(Cinema, FakeMail(), FakePayments(Answer.Accepted("p-1")))
    runtime.send(Booking("ann", Booking.Command.Request(7)))
    runtime.send(Booking("bob", Booking.Command.Request(7)))
    assertEquals(runtime.state(Booking, "bob"), Booking.State.Refused("ann has the seat"))
  }

  test("a policy handles the outcome that a capability returns") {
    val runtime = TestRuntime(Cinema, FakeMail(), FakePayments(Answer.Refused("no funds")))
    runtime.send(Booking("ann", Booking.Command.Request(7)))
    assertEquals(runtime.state(Seat, 7), Seat.State(None))
    assertEquals(runtime.state(Booking, "ann"), Booking.State.Refused("no funds"))
  }

  test("each command that a policy sends is its own, even when it equals another one, and views fold its events") {
    val runtime = TestRuntime(Bonuses)
    runtime.send(Referral("ann", Referral.Command.Refer(List("bob", "cy"))))
    assertEquals(runtime.read(Earnings("ann")), 20)
  }

  test("a policy that a model lists twice reacts to each event once") {
    val payments = new FakePayments(Answer.Accepted("p-1"))
    val runtime  = TestRuntime(Cinema(BoxOffice), FakeMail(), payments)
    runtime.send(Booking("ann", Booking.Command.Request(7)))
    assertEquals(payments.charged.toList, List("ann"))
  }

  test("a runtime fails when it isn't given a capability that a policy needs, naming each") {
    assertNoDiff(
      intercept[AssertionError](TestRuntime(Cinema)).getMessage,
      """|BoxOffice needs a Payments. Give the runtime one.
         |BoxOffice needs a Mail. Give the runtime one.
         |""".stripMargin
    )
    assertEquals(intercept[AssertionError](TestRuntime(Cinema, FakeMail())).getMessage, "BoxOffice needs a Payments. Give the runtime one.")
  }

  test("a runtime fails when the retries of a policy are invalid, as a runtime would refuse them, with its other problems") {
    val invalid = "Hasty's retries are invalid: attempts is 0, and must be at least 1, max is shorter than first."
    assertEquals(intercept[AssertionError](TestRuntime(Hastily)).getMessage, invalid)
    assertEquals(
      intercept[AssertionError](TestRuntime(crucible.Model[Unit](Points)(Hasty))).getMessage,
      s"Hasty reads events from Refund. Add Refund to this model.\n$invalid"
    )
  }

  test("a runtime fails when a policy reads the events of an aggregate that its model doesn't list, or sends it a command") {
    assertEquals(
      intercept[AssertionError](TestRuntime(crucible.Model[Unit](Points)(Bonus))).getMessage,
      "Bonus reads events from Referral. Add Referral to this model."
    )
    assertEquals(
      intercept[AssertionError](
        TestRuntime(crucible.Model[Unit](Referral)(Bonus)).send(Referral("ann", Referral.Command.Refer(List("bob"))))
      ).getMessage,
      "Bonus sends commands to Points. Add Points to this model."
    )
  }

  test("a policy can't send a command once it has handled the event, or while a command that it sent is decided") {
    var kept    = List.empty[() => Unit]
    val later   = new Later { def keep(send: () => Unit)(using CallContext): Unit = kept = send :: kept }
    val runtime = TestRuntime(crucible.Model[Unit](Task)(Keeper), later)
    val message = "Keeper can only send commands while it handles an event."
    runtime.send(Task("a", Task.Command.Add))
    assertEquals(intercept[AssertionError](kept.foreach(_())).getMessage, message)
    assertEquals(intercept[AssertionError](runtime.send(Task("b", Task.Command.Run(() => ())))).getMessage, message)
    assertEquals(runtime.state(Task, "a"), 1)
  }

  test("a policy can't send a command once it failed to handle the event") {
    var kept    = List.empty[() => Unit]
    val later   = new Later {
      def keep(send: () => Unit)(using CallContext): Unit = {
        kept = send :: kept
        throw new IllegalStateException("down")
      }
    }
    val runtime = TestRuntime(crucible.Model[Unit](Task)(Keeper), later)
    intercept[IllegalStateException](runtime.send(Task("a", Task.Command.Add)))
    intercept[AssertionError](kept.foreach(_()))
    assertEquals(runtime.state(Task, "a"), 1)
  }

  test("the events of a command that a capability sends to the runtime are handled after those before them") {
    var call    = () => ()
    val later   = new Later { def keep(send: () => Unit)(using CallContext): Unit = call() }
    val mail    = new FakeMail
    val runtime = TestRuntime(crucible.Model[Unit](Task)(Keeper, Journal), later, mail)
    call = () => {
      call = () => ()
      runtime.send(Task("b", Task.Command.Add)): Unit
    }
    runtime.send(Task("a", Task.Command.Add))
    assertEquals(mail.written.toList, List("a" -> "added", "b" -> "added"))
  }
}
