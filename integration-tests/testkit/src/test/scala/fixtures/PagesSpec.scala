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
}

// A line for each change to the points of a member and for each of their friends.
object Journal extends View[(String, EventId), String] {
  def initial = ""

  val on = from(Points) {
    case (member, Points.Event.Earned(points)) => at((member, eventId))(_ + s"earned $points")
    case (member, Points.Event.Spent(points))  => at((member, eventId))(_ + s"spent $points")
  } orElse from(Referral) {
    case (member, Referral.Event.Referred(friend)) => at((member, eventId))(_ + s"referred $friend")
  }
}
