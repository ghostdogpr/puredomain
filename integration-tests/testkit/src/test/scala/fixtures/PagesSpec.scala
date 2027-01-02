package fixtures

import puredomain.*
import puredomain.testkit.*

class PagesSpec extends munit.FunSuite {
  import Points.Command.{Earn, Spend}
  import Referral.Command.Refer

  private def openJournal() = TestRuntime(Model(Points, Referral)(Earnings, Journal))

  private def pages[A](read: Option[String] => Page[A]): List[Vector[A]] =
    List.unfold(Option(read(None)))(_.map(page => (page.values, page.next.map(next => read(Some(next))))))

  test("a view lists its keys a page at a time, by the first event that changed each one, from the newest or the oldest") {
    val runtime = openJournal()
    for ((member, points) <- List("cat" -> 1, "ann" -> 2, "bob" -> 3, "dan" -> 0, "cat" -> 4)) {
      runtime.advance(1.minute)
      runtime.send(Points(member, Earn(points)))
    }
    assertEquals(
      pages(after => runtime.read(Earnings.newest(2, after))),
      List(Vector("dan" -> 0, "bob" -> 3), Vector("ann" -> 2, "cat" -> 5))
    )
    assertEquals(
      pages(after => runtime.read(Earnings.oldest(3, after = after))),
      List(Vector("cat" -> 5, "ann" -> 2, "bob" -> 3), Vector("dan" -> 0))
    )
  }

  test("a view lists the keys that start with the same part, such as the lines of one member") {
    val runtime                              = openJournal()
    def send(points: Int*)                   = points.foreach { n =>
      runtime.advance(1.minute)
      runtime.send(Points("ann", Earn(n)))
      runtime.send(Points("bob", Earn(n * 10)))
    }
    def lines(page: Page[(EventId, String)]) = page.copy(values = page.values.map((event, line) => (event.time, line)))
    send(1, 2, 3)
    val start                                = runtime.now - 2.minutes
    val first                                = lines(runtime.read(Journal.of("ann").newest(2)))
    assertEquals(first.values, Vector((start + 2.minutes, "earned 3"), (start + 1.minute, "earned 2")))
    assertEquals(lines(runtime.read(Journal.of("ann").newest(2, after = first.next))), Page(Vector((start, "earned 1")), None))
    assertEquals(lines(runtime.read(Journal.of("bob").oldest(1))).values, Vector((start, "earned 10")))
    assertEquals(runtime.read(Journal.of("cat").newest(2)), Page(Vector.empty, None))
  }

  test("the events of one instance at the same time stay in order, and each one has its own id, even in another aggregate") {
    val runtime = openJournal()
    runtime.send(Referral("ann", Refer(List("dan", "bob"))))
    runtime.send(Referral("ann", Refer(List("cat"))))
    runtime.send(Points("ann", Earn(1)))
    runtime.send(Points("ann", Spend(1)))
    val lines   = runtime.read(Journal.of("ann").oldest(10)).values.map(_(1))
    assertEquals(lines.filter(_.startsWith("referred")), Vector("referred dan", "referred bob", "referred cat"))
    assertEquals(lines.filterNot(_.startsWith("referred")), Vector("earned 1", "spent 1"))
    assertEquals(runtime.read(Journal.of("ann").newest(10)).values.map(_(1)), lines.reverse)
  }

  test("any count and any text are accepted, and a text that can't be from a page gives the first one") {
    val runtime = openJournal()
    runtime.send(Points("ann", Earn(1)))
    for (after <- List("", "\u0000", "\ud800", "f" * 100000))
      assertEquals(runtime.read(Earnings.newest(Int.MaxValue, after = Some(after))), Page(Vector("ann" -> 1), None))
    for (count <- List(0, -1)) assertEquals(runtime.read(Earnings.newest(count)), Page(Vector.empty, None))
  }

  test("an aggregate lists the instances that have a saved state a page at a time, by their first saves, from the newest or the oldest") {
    val runtime                  = TestRuntime(Bank)
    val List(ann, bob, cat, dan) = List("ann", "bob", "cat", "dan").map(AccountId(_)): @unchecked
    for ((account, amount) <- List(cat -> 1, ann -> 2, bob -> 3, cat -> 4)) {
      runtime.advance(1.minute)
      runtime.send(Account(account, Account.Command.Deposit(amount)))
    }
    runtime.send(Account(ann, Account.Command.Withdraw(2)))
    assert(runtime.send(Account(dan, Account.Command.Withdraw(1))).isLeft)
    assertEquals(pages(after => runtime.query(Account.all.newest(2, after))), List(Vector(bob -> 3, ann -> 0), Vector(cat -> 5)))
    assertEquals(pages(after => runtime.query(Account.all.oldest(2, after))), List(Vector(cat -> 5, ann -> 0), Vector(bob -> 3)))
    runtime.delete(Account, cat)
    assertEquals(runtime.query(Account.all.oldest(10)), Page(Vector(ann -> 0, bob -> 3), None))
    runtime.advance(1.minute)
    runtime.send(Account(cat, Account.Command.Deposit(6)))
    assertEquals(runtime.query(Account.all.oldest(10)).values, Vector(ann -> 0, bob -> 3, cat -> 6))
  }

  test("the instances of a state machine and those of an aggregate that reads a context are listed without one") {
    val helpdesk = TestRuntime(Helpdesk)
    helpdesk.send(Ticket(1, Ticket.Command.Assign("bob")), Agent("ann"))
    assertEquals(helpdesk.query(Ticket.all.newest(10)).values, Vector(1 -> Ticket.State.Assigned("bob")))
    val wiki     = TestRuntime(Wiki)
    wiki.send(Document("home", Document.Command.Edit), Editor("ann", admin = true))
    assertEquals(wiki.query(Document.all.newest(10)).values, Vector("home" -> List("ann")))
  }

  test("the instances that have a key are listed a page at a time, by their first saves, as long as they have it") {
    val helpdesk                                                    = TestRuntime(Helpdesk)
    def assign(tickets: Int*)(to: String, by: String = "ann"): Unit = tickets.foreach { ticket =>
      helpdesk.advance(1.minute)
      helpdesk.send(Ticket(ticket, Ticket.Command.Assign(to)), Agent(by))
    }
    def pagesOf(agent: String)                                      = pages(after => helpdesk.query(Ticket.assignedTo(agent).oldest(2, after))).map(_.map(_(0)))
    assign(1, 2, 3, 4)(to = "ann")
    assign(5)(to = "bob")
    assertEquals(pagesOf("ann"), List(Vector(1, 2), Vector(3, 4)))
    assertEquals(helpdesk.query(Ticket.assignedTo("ann").newest(1)).values, Vector(4 -> Ticket.State.Assigned("ann")))
    assign(2)(to = "bob")
    helpdesk.send(Ticket(3, Ticket.Command.Close), Agent("ann"))
    assertEquals((pagesOf("ann"), pagesOf("bob")), (List(Vector(1, 4)), List(Vector(2, 5))))
    helpdesk.delete(Ticket, 1)
    assertEquals(pagesOf("ann"), List(Vector(4)))
    assign(1)(to = "ann")
    assertEquals(pagesOf("ann"), List(Vector(4, 1)))
  }

  test("an instance that has several keys is listed once under each of them") {
    val wiki                                       = TestRuntime(Wiki)
    def edit(page: String, editors: String*): Unit = editors.foreach { editor =>
      wiki.advance(1.minute)
      wiki.send(Document(page, Document.Command.Edit), Editor(editor, admin = true))
    }
    def editedBy(editor: String)                   = wiki.query(Document.editedBy(editor).oldest(10)).values.map(_(0))
    edit("home", "ann", "bob", "ann")
    edit("help", "bob")
    assertEquals(List("ann", "bob", "cat").map(editedBy), List(Vector("home"), Vector("home", "help"), Vector()))
  }
}

object Journal extends View[(String, EventId), String] {
  def initial = ""

  val on = from(Points) {
    case (member, Points.Event.Earned(points)) => update((member, eventId))(_ + s"earned $points")
    case (member, Points.Event.Spent(points))  => update((member, eventId))(_ + s"spent $points")
  } orElse from(Referral) {
    case (member, Referral.Event.Referred(friend)) => update((member, eventId))(_ + s"referred $friend")
  }
}
