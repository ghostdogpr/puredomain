package fixtures

import scala.collection.mutable

import crucible.*
import crucible.testkit.*

class PoliciesSpec extends munit.FunSuite {

  final private class FakePayments(answer: Answer) extends Payments {
    val charged                                        = mutable.ListBuffer.empty[String]
    def charge(booking: String)(using CallKey): Answer = {
      charged += booking
      answer
    }
  }

  private class FakeMail extends Mail {
    val written                                              = mutable.ListBuffer.empty[(String, String)]
    def write(to: String, text: String)(using CallKey): Unit = written += ((to, text))
  }

  final private class FakeTransfers extends Transfers {
    val calls                                                          = mutable.ListBuffer.empty[(amount: Int, key: String)]
    var isDown                                                         = false
    def transfer(to: String, amount: Int)(using call: CallKey): String = {
      calls += ((amount, call.key))
      if (isDown) throw new IllegalStateException("the bank is down")
      s"t-$to-$amount"
    }
  }

  final private class FakeNotices extends Notices {
    val keys                                                      = mutable.ListBuffer.empty[String]
    var isDown                                                    = false
    def tell(to: String, text: String)(using call: CallKey): Unit = {
      keys += call.key
      if (isDown) throw new IllegalStateException("the mail is down")
    }
  }

  test("a policy reacts to the events of two aggregates, calls its capabilities and sends commands that are decided before send returns") {
    val mail    = new FakeMail
    val runtime = TestRuntime(Cinema, mail, FakePayments(Answer.Accepted("p-1")))
    assertEquals(runtime.send(Booking("ann", Booking.Command.Request(7))), Right(()))
    assertEquals(runtime.state(Seat, 7), Seat.State(Some("ann")))
    assertEquals(runtime.state(Booking, "ann"), Booking.State.Confirmed("p-1"))
    assertEquals(mail.written.toList, List("ann" -> "confirmed"))
  }

  test("the calls of a policy for an event share a key, which is the same when the policy is tried again") {
    val (transfers, notices) = (new FakeTransfers, new FakeNotices)
    val runtime              = TestRuntime(Refunding, transfers, notices)
    notices.isDown = true
    runtime.send(Refund("ann", Refund.Command.Ask(10)))
    notices.isDown = false
    runtime.advance(1.second)
    runtime.send(Refund("bob", Refund.Command.Ask(20)))
    val keys                 = transfers.calls.map(_.key)
    assertEquals(keys.map(keys.indexOf(_)).toList, List(0, 0, 2))
    assertEquals(notices.keys, keys)
    // The command that is sent between the calls is applied once.
    assertEquals(runtime.query(Refund.transfers("ann")), Right(List("t-ann-10")))
  }

  test("each suffix gives another key, also in a method that a policy's cases share") {
    val (transfers, notices) = (new FakeTransfers, new FakeNotices)
    val runtime              = TestRuntime(Model(Refund)(Halves), transfers, notices)
    runtime.send(Refund("ann", Refund.Command.Ask(5)))
    assertEquals(transfers.calls.map(_.amount).toList, List(2, 3))
    assertEquals(transfers.calls.map(_.key).distinct.size, 2)
    assertEquals(notices.keys, transfers.calls.map(_.key))
  }

  test("a policy that sends two commands to an instance with the same key gives up at once, even if they are equal or it catches the failure") {
    for (amount <- List(1, 2)) {
      val runtime = TestRuntime(Model(Refund)(Duplicates))
      runtime.send(Refund("ann", Refund.Command.Ask(amount)))
      assertEquals(runtime.query(Refund.transfers("ann")), Right(List("t-1")))
      assertEquals(runtime.deadLetters.map(_.attempts), List(1))
      val advice  = "Give the second one its own key, such as send(...)(using key(\"second\"))."
      assert(runtime.deadLetters.forall(_.error.endsWith(advice)))
    }
  }

  test("a policy that fails doesn't fail its command, and is tried again as its retries say, then its event is a dead letter") {
    val transfers = new FakeTransfers
    val runtime   = TestRuntime(Refunding, transfers, new FakeNotices)
    transfers.isDown = true
    assertEquals(runtime.send(Refund("ann", Refund.Command.Ask(10))), Right(()))
    // The policy makes three attempts, and waits 1 second, then 2.
    val tries     = List(0.seconds, 1.second, 1.second, 1.second, 1.hour).map { wait =>
      runtime.advance(wait)
      (transfers.calls.size, runtime.deadLetters.size)
    }
    assertEquals(tries, List((1, 0), (2, 0), (2, 0), (3, 1), (3, 1)))
    assertEquals(
      runtime.deadLetters.map(l => (l.policy, l.aggregate, l.instance, l.event, l.error, l.attempts)),
      List(("Refunds", "Refund", "ann", "Asked(10)", "java.lang.IllegalStateException: the bank is down", 3))
    )
  }

  test("the onFailure of a policy with three attempts handles the event after the third one") {
    val (transfers, notices) = (new FakeTransfers, new FakeNotices)
    val runtime              = TestRuntime(Model(Refund)(PatientPayouts), transfers, notices)
    transfers.isDown = true
    runtime.send(Refund("ann", Refund.Command.Ask(10)))
    val calls                = List(0.seconds, 1.second, 2.seconds, 1.day).map { wait =>
      runtime.advance(wait)
      (transfers.calls.size, notices.keys.size)
    }
    assertEquals(calls, List((1, 0), (2, 0), (3, 1), (3, 1)))
    assertEquals(runtime.deadLetters, Nil)
  }

  test("an event that no case of onFailure matches is a dead letter with the error of the last attempt") {
    val (transfers, notices) = (new FakeTransfers, new FakeNotices)
    val runtime              = TestRuntime(PayingOnce, transfers, notices)
    transfers.isDown = true
    runtime.send(Refund("ann", Refund.Command.Ask(5)))
    assertEquals(runtime.deadLetters.map(l => (l.error, l.attempts)), List(("java.lang.IllegalStateException: the bank is down", 1)))
    assertEquals(notices.keys.toList, Nil)
  }

  test("an onFailure that fails is tried again with its own key and the default retries, then its event is a dead letter, whose replay runs on") {
    val (transfers, notices) = (new FakeTransfers, new FakeNotices)
    val runtime              = TestRuntime(PayingOnce, transfers, notices)
    transfers.isDown = true
    notices.isDown = true
    runtime.send(Refund("ann", Refund.Command.Ask(10)))
    val tries                = List(0.seconds, 1.second, 2.seconds, 507.seconds, 1.second, 1.hour).map { wait =>
      runtime.advance(wait)
      (notices.keys.size, runtime.deadLetters.size)
    }
    assertEquals(tries, List((1, 0), (2, 0), (3, 0), (9, 0), (10, 1), (10, 1)))
    assertEquals(runtime.deadLetters.map(l => (l.error, l.attempts)), List(("java.lang.IllegalStateException: the mail is down", 1)))
    assertEquals(transfers.calls.size, 1)
    assertEquals((notices.keys ++ transfers.calls.map(_.key)).distinct.size, 2)
    assert(!transfers.calls.exists(call => notices.keys.exists(_.startsWith(CallKey(call.key)("").key))))

    transfers.isDown = false
    assertEquals(runtime.deadLetters.map(runtime.replay), List(true))
    assertEquals(runtime.query(Refund.transfers("ann")), Right(List("t-ann-10")))
    assertEquals((transfers.calls.size, transfers.calls.map(_.key).distinct.size, notices.keys.size), (2, 1, 10))
  }

  test("a policy that fails with an error that isn't an exception, or is interrupted, is tried again too") {
    for (error <- List(new ExceptionInInitializerError("a bug"), new InterruptedException("a timeout"))) {
      val transfers = new Transfers { def transfer(to: String, amount: Int)(using CallKey): String = throw error }
      val runtime   = TestRuntime(Refunding, transfers, new FakeNotices)
      runtime.send(Refund("ann", Refund.Command.Ask(10)))
      runtime.advance(1.minute)
      assertEquals(runtime.deadLetters.map(l => (l.error, l.attempts)), List((error.toString, 3)))
    }
  }

  test("the policies of an aggregate whose names differ by what comes before a space each handle its events") {
    val mail    = new FakeMail
    val runtime = TestRuntime(Model(Task)(`Add mail`, `Count mail`), mail)
    runtime.send(Task("a", Task.Command.Add))
    assertEquals(mail.written.toList.sorted, List("a" -> "added", "a" -> "counted"))
    assertEquals(
      intercept[IllegalArgumentException](TestRuntime(Model(Task)(`Add mail`, `Count mail`))).getMessage,
      "Add mail needs a Mail. Give the runtime one.\nCount mail needs a Mail. Give the runtime one."
    )
  }

  test("a policy that names a capability and another one that extends it calls the implementation of each") {
    val (mail, fast) = (new FakeMail, new FakeMail with FastMail)
    val runtime      = TestRuntime(Model(Task)(Express), mail, fast)
    runtime.send(Task("a", Task.Command.Add))
    assertEquals((mail.written.toList, fast.written.toList), (List("a" -> "added"), List("a" -> "added fast")))
  }

  test("the later events of an instance wait until a policy handles the first one or gives up, and those of others don't") {
    val transfers = new FakeTransfers
    val runtime   = TestRuntime(Refunding, transfers, new FakeNotices)
    transfers.isDown = true
    runtime.send(Refund("ann", Refund.Command.Ask(10)))
    runtime.advance(1.second)
    runtime.send(Refund("ann", Refund.Command.Ask(20)))
    transfers.isDown = false
    runtime.send(Refund("bob", Refund.Command.Ask(5)))
    assertEquals(transfers.calls.map(_.amount).toList, List(10, 10, 5))
    transfers.isDown = true
    runtime.advance(2.seconds)
    // The first event is a dead letter, so the second one gets its first attempt.
    assertEquals((runtime.deadLetters.map(_.event), transfers.calls.map(_.amount).toList), (List("Asked(10)"), List(10, 10, 5, 10, 20)))
    transfers.isDown = false
    runtime.advance(1.second)
    assertEquals(runtime.query(Refund.transfers("ann")), Right(List("t-ann-20")))
  }

  test("the policies of several instances are tried again in the order of their events, which is the same each time a test runs") {
    val transfers = new FakeTransfers
    val runtime   = TestRuntime(Refunding, transfers, new FakeNotices)
    val amounts   = (1 to 8).toList
    transfers.isDown = true
    amounts.foreach(amount => runtime.send(Refund(s"refund-$amount", Refund.Command.Ask(amount))))
    runtime.advance(1.second)
    assertEquals(transfers.calls.map(_.amount).toList, amounts ++ amounts)
  }

  test("replaying a dead letter runs its policy again before it returns, with the same keys and new retries, and dropping one removes it") {
    val transfers              = new FakeTransfers
    val runtime                = TestRuntime(Refunding, transfers, new FakeNotices)
    def letters(event: String) = runtime.deadLetters.filter(_.event == event)
    def callsOf(amount: Int)   = transfers.calls.filter(_.amount == amount).toList
    transfers.isDown = true
    List(10, 20).foreach(amount => runtime.send(Refund("ann", Refund.Command.Ask(amount))))
    runtime.advance(1.minute)
    assertEquals(runtime.deadLetters.map(_.event), List("Asked(10)", "Asked(20)"))

    val first = letters("Asked(10)")
    assertEquals(first.map(runtime.replay), List(true))
    assertEquals((callsOf(10).size, letters("Asked(10)")), (4, Nil))
    runtime.advance(1.minute)
    assertEquals((callsOf(10).size, letters("Asked(10)").size), (6, 1))

    transfers.isDown = false
    assertEquals(first.map(runtime.replay), List(false))
    assertEquals(letters("Asked(10)").map(runtime.replay), List(true))
    assertEquals(runtime.query(Refund.transfers("ann")), Right(List("t-ann-10")))
    assertEquals(callsOf(10).map(_.key).distinct.size, 1)

    val second = letters("Asked(20)")
    assertEquals(second.map(runtime.drop), List(true))
    assertEquals((second.map(runtime.drop), runtime.deadLetters), (List(false), Nil))
    runtime.advance(1.day)
    assertEquals(callsOf(20).size, 3)
  }

  test("an assertion that fails in a capability fails the test that sends the command, and its event isn't a dead letter") {
    val payments = new Payments {
      def charge(booking: String)(using CallKey): Answer = {
        assertEquals(booking, "bob")
        Answer.Accepted("p-1")
      }
    }
    val runtime  = TestRuntime(Cinema, FakeMail(), payments)
    intercept[munit.ComparisonFailException](runtime.send(Booking("ann", Booking.Command.Request(7))))
    assertEquals(runtime.deadLetters, Nil)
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

  test("a policy sends equal commands to an instance with two keys, and views fold the events of both") {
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
      intercept[IllegalArgumentException](TestRuntime(Cinema)).getMessage,
      """|BoxOffice needs a Payments. Give the runtime one.
         |BoxOffice needs a Mail. Give the runtime one.
         |""".stripMargin
    )
    assertEquals(intercept[IllegalArgumentException](TestRuntime(Cinema, FakeMail())).getMessage, "BoxOffice needs a Payments. Give the runtime one.")
  }

  test("a runtime fails when the retries of a policy are invalid, as a runtime would refuse them, with its other problems") {
    val invalid = "Hasty's retries are invalid: attempts is 0, and must be at least 1, max is shorter than first."
    assertEquals(intercept[IllegalArgumentException](TestRuntime(Hastily)).getMessage, invalid)
    assertEquals(
      intercept[IllegalArgumentException](TestRuntime(Model(Points)(Hasty))).getMessage,
      s"Hasty reads events from Refund. Add Refund to this model.\n$invalid"
    )
  }

  test("a runtime fails when a policy reads the events of an aggregate that its model doesn't list") {
    assertEquals(
      intercept[IllegalArgumentException](TestRuntime(Model(Points)(Bonus))).getMessage,
      "Bonus reads events from Referral. Add Referral to this model."
    )
  }

  test("a policy that sends a command to an aggregate that the model doesn't list fails to handle its event") {
    val runtime = TestRuntime(Model(Referral)(Bonus))
    runtime.send(Referral("ann", Referral.Command.Refer(List("bob"))))
    runtime.advance(1.hour)
    assertEquals(runtime.deadLetters.map(_.error), List("java.lang.IllegalArgumentException: Points isn't listed by the model."))
  }

  test("a policy can't send a command once it has handled the event, or failed to") {
    for (isDown <- List(false, true)) {
      var kept    = List.empty[() => Unit]
      val later   = new Later {
        def keep(send: () => Unit)(using CallKey): Unit = {
          kept = send :: kept
          if (isDown) throw new IllegalStateException("down")
        }
      }
      val runtime = TestRuntime(Model(Task)(Keeper), later)
      runtime.send(Task("a", Task.Command.Add))
      assertEquals(
        kept.map(send => intercept[IllegalStateException](send()).getMessage),
        List("Keeper can only call its capabilities and send commands while it handles an event.")
      )
      assertEquals(runtime.state(Task, "a"), 1)
    }
  }

  test("the events of a command that a capability sends to the runtime are handled once the policy has handled its event") {
    val mail    = new FakeMail
    var call    = () => ()
    var during  = List.empty[(String, String)]
    val later   = new Later { def keep(send: () => Unit)(using CallKey): Unit = call() }
    val runtime = TestRuntime(Model(Task)(Keeper, Journal), later, mail)
    call = () => {
      call = () => ()
      runtime.send(Task("b", Task.Command.Add)): Unit
      during = mail.written.toList
    }
    runtime.send(Task("a", Task.Command.Add))
    assertEquals((during, mail.written.toList), (Nil, List("a" -> "added", "b" -> "added")))
  }
}

object `Add mail` extends Policy[Mail] {
  val on = from(Task) { case (task, Task.Event.Added) => Mail.write(task, "added") }
}

// Pays each refund in two transfers, through a method.
object Halves extends Policy[(Transfers, Notices)] {
  private def pay(refund: String, half: String, amount: Int): Handling[Unit] = {
    Transfers.transfer(refund, amount)(using key(half)): Unit
    Notices.tell(refund, s"refunded $amount")(using key(half))
  }

  val on = from(Refund) {
    case (refund, Refund.Event.Asked(amount)) =>
      pay(refund, "first", amount / 2)
      pay(refund, "second", amount - amount / 2)
  }
}

object Duplicates extends Policy[Unit] {
  val on = from(Refund) {
    case (refund, Refund.Event.Asked(amount)) =>
      send(Refund(refund, Refund.Command.Settle("t-1")))
      try send(Refund(refund, Refund.Command.Settle(s"t-$amount")))
      catch { case _: Exception => () }
  }
}

object `Count mail` extends Policy[Mail] {
  val on = from(Task) { case (task, Task.Event.Added) => Mail.write(task, "counted") }
}

trait FastMail extends Mail

object FastMail extends Capability[FastMail]

object Express extends Policy[(Mail, FastMail)] {
  val on = from(Task) {
    case (task, Task.Event.Added) =>
      Mail.write(task, "added")
      FastMail.write(task, "added fast")
  }
}
