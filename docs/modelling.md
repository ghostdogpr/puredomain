# Lesson bookings

A tennis club has two places per lesson. Ann books one for Saturday. Ben wants to bring a friend, so he needs both places. His booking should fail until Ann cancels.

We'll build a list of lessons for each member and send a confirmation for each successful booking. The lesson decides who gets a place. The list and the email both depend on that decision.

<img src="./images/club.svg" width="586" style="margin: 1.5rem auto" alt="Lesson sends its events to the MyLessons view and to the ConfirmBookings policy, which calls the Mail capability." />

## Set up the project

Use Scala CLI with JDK 21 or later. Save the files on this page in one directory, starting with `project.scala`.

```scala [project.scala]
//> using scala 3.10.1
//> using dep com.github.ghostdogpr::puredomain-core:@VERSION@
//> using test.dep com.github.ghostdogpr::puredomain-testkit:@VERSION@
//> using test.dep org.scalameta::munit:1.3.7
```

## Choose the aggregate

If Ann and Ben book at the same time, their requests must compete for the same places. Keep all the bookings for one lesson together. Different lessons can take bookings independently.

Save this as `Lesson.scala`. The lesson id selects the [aggregate instance](./aggregates.md#identity-and-context). The member making the request is its `context`, so `Cancel` needs no arguments.

```scala [Lesson.scala]
import scala.language.experimental.safe

import puredomain.*

case class LessonId(value: String)
case class Member(id: String)

enum Party(val size: Int) {
  case Solo extends Party(1)
  case Pair extends Party(2)
}

object Lesson extends Aggregate[LessonId, Member] {
  case class AlreadyBooked()
  case class NotEnoughRoom(free: Int)
  case class NoBooking()

  enum Command[+E, +A] {
    case Book(party: Party) extends Command[AlreadyBooked | NotEnoughRoom, Int]
    case Cancel extends Command[NoBooking, Unit]
  }

  case class State(bookings: Map[Member, Party]) {
    def free: Int = 2 - bookings.values.map(_.size).sum
    def book(member: Member, party: Party): State =
      State(bookings.updated(member, party))
    def cancel(member: Member): State = State(bookings.removed(member))
  }

  def initial: State = State(Map.empty)

  enum Event {
    case Booked(member: Member, party: Party)
    case Cancelled(member: Member)
  }

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Book(party) =>
      ensure(!state.bookings.contains(context), AlreadyBooked())
      ensure(state.free >= party.size, NotEnoughRoom(state.free))
      update(_.book(context, party))
      emit(Event.Booked(context, party))
      state.free
    case Command.Cancel =>
      ensure(state.bookings.contains(context), NoBooking())
      update(_.cancel(context))
      emit(Event.Cancelled(context))
  }

  override val invariants = List(
    onState("at most two players per lesson")(_.free >= 0)
  )
}
```

The bookings tell us who can cancel and how many places each cancellation frees up. We can calculate `free` from those bookings without maintaining a separate counter.

Ann's `Book(Solo)` returns `1` and emits `Booked`. Ben's `Book(Pair)` fails the second check. He gets `NotEnoughRoom(1)` and the lesson emits no event.

## List a member's lessons

Ann wants to see all her lessons. The club stores bookings by lesson, so we need a [view](./events-and-views.md) keyed by member. Save this as `MyLessons.scala`.

```scala [MyLessons.scala]
import scala.language.experimental.safe

import puredomain.*

object MyLessons extends View[Member, Set[LessonId]] {
  def initial = Set.empty[LessonId]

  val on = from(Lesson) {
    case (id, Lesson.Event.Booked(member, _)) => update(member)(_ + id)
    case (id, Lesson.Event.Cancelled(member)) => update(member)(_ - id)
  }
}
```

`from(Lesson)` supplies the lesson id with each event. `update(member)(_ + id)` adds the lesson to that member's set. Ann's set gains Saturday when she books and loses it when she cancels. The view can lag behind, so `Lesson` always checks its own bookings when deciding whether a place is free.

## Send a confirmation

A [policy](./policies.md) reacts to the same `Booked` event. It calls a capability, `Mail`, that the application implements. Save the capability, policy and model together in `Club.scala`.

```scala [Club.scala]
import scala.language.experimental.safe

import puredomain.*

trait Mail {
  def confirm(member: Member, lesson: LessonId, party: Party)(using CallKey): Unit
}

object Mail extends Capability[Mail]

object ConfirmBookings extends Policy(Mail) {
  val on = from(Lesson) {
    case (id, Lesson.Event.Booked(member, party)) =>
      Mail.confirm(member, id, party)
  }
}

val Club = Model(Lesson)(MyLessons, ConfirmBookings)
```

A cancellation has no matching case, so it sends no email. If the policy [retries](./policies.md#retries) after a crash, `confirm` receives the same `CallKey`. Pass its `key` to an email provider that supports idempotency keys to prevent duplicate confirmations.

`Club.mermaid` returns the diagram at the top of the page as Mermaid text.

## Test the booking sequence

Save this as `ClubSpec.test.scala`. The first test checks the lesson's capacity. The second uses a fake mail service to check who gets a confirmation.

```scala [ClubSpec.test.scala]
import puredomain.CallKey
import puredomain.testkit.*

class ClubSpec extends munit.FunSuite {
  import Lesson.Command.*

  private val saturday = LessonId("Saturday")
  private val ann = Member("Ann")
  private val ben = Member("Ben")

  test("at most two players per lesson") {
    given Sample[LessonId] = Sample(saturday)
    given Sample[Member] = Sample(ann, ben)
    Lesson.check()
  }

  class FakeMail extends Mail {
    var sent = List.empty[(Member, LessonId, Party)]

    def confirm(member: Member, lesson: LessonId, party: Party)(using CallKey): Unit =
      sent = sent :+ (member, lesson, party)
  }

  test("Ben can book once Ann cancels") {
    val mail = new FakeMail
    val club = TestRuntime(Club, mail)

    assertEquals(club.send(Lesson(saturday, Book(Party.Solo)), ann), Right(1))
    val rejected = club.send(Lesson(saturday, Book(Party.Pair)), ben)
    assertEquals(rejected, Left(Lesson.NotEnoughRoom(1)))
    assertEquals(club.read(MyLessons(ann)), Set(saturday))
    assertEquals(club.read(MyLessons(ben)), Set.empty[LessonId])
    assertEquals(mail.sent, List((ann, saturday, Party.Solo)))

    assertEquals(club.send(Lesson(saturday, Cancel), ann), Right(()))
    assertEquals(club.send(Lesson(saturday, Book(Party.Pair)), ben), Right(0))
    assertEquals(club.read(MyLessons(ann)), Set.empty[LessonId])
    assertEquals(club.read(MyLessons(ben)), Set(saturday))
    assertEquals(mail.sent, List((ann, saturday, Party.Solo), (ben, saturday, Party.Pair)))
  }
}
```

Run both tests.

```sh
scala test .
```

Both should pass. [TestRuntime](./testing.md#following-a-command-through-the-model) processes the events before `send` returns, so the test can read the view and check the emails immediately. After Ann cancels, Ben gets both places. Each member gets one confirmation.

## Can we overbook a lesson?

Suppose the club used to take only individual bookings. Replace `state.free >= party.size` with the old rule, `state.free > 0`. Run the tests again. The [invariant check](./invariants.md) finds a way to book three players.

```
Lesson LessonId(Saturday) breaks "at most two players per lesson" after 2 commands:
     State(Map())
  1. Member(Ann): Book(Solo) → State(Map(Member(Ann) -> Solo))
  2. Member(Ben): Book(Pair) → State(Map(Member(Ann) -> Solo, Member(Ben) -> Pair))
```

The samples give `check` the names Ann and Ben. It picks the commands and their order. Restore the original rule and run the tests again. With these samples, the search reaches six states. The lesson can be empty, either member can book alone or with a friend, or both can book separately.

## Try a duplicate booking

Send `Book(Party.Solo)` twice for Ann. Check the second reply, her list of lessons and the confirmations. What changes if you remove the first `ensure` in `Book`?

::: details Expected results
With the rule in place, Ann gets `Left(Lesson.AlreadyBooked())`. Without it, she gets `Right(1)` and a second confirmation. Her list still shows Saturday once because the view holds a set.

`Lesson.check()` still passes. The capacity invariant says nothing about duplicate confirmations.
:::
