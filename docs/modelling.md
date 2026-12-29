# Modelling your business

A tennis club offers lessons for up to two players. A member can book a place for themselves or bring a friend. Each member can make one booking per lesson and can cancel it to free up the places.

Ann books a place for Saturday. A minute later, Ben tries to book the same lesson for himself and a friend. The club has to turn him down, even though there's still a place left. If Ann cancels, Ben can try again.

Let's write those rules, then give members a list of their lessons and send them a confirmation when they book. You can run the [complete example](#the-complete-example) with Scala CLI.

## Set up the project

To follow along, use Scala CLI with JDK 21 or later. Create an empty directory and save these settings as `project.scala` inside it. Keep all three files in this directory.

```scala
//> using scala 3.10.1
//> using dep com.github.ghostdogpr::puredomain-core:@VERSION@
//> using test.dep com.github.ghostdogpr::puredomain-testkit:@VERSION@
//> using test.dep org.scalameta::munit:1.3.7
```

## What can a member ask for?

Start with the requests the club has to answer. Each one is a **command**.

- **Book a lesson.** The club tells the member how many places are left. It rejects the booking if the member has already booked that lesson or if there aren't enough places.
- **Cancel a booking.** The club frees up the places. It rejects the cancellation if the member has no booking for that lesson.

Let's create a file called `Club.scala` and define the types we'll need. We can use an enum for the two sizes the club accepts. That way there's no need to check for a booking of zero players or three.

```scala
import scala.language.experimental.safe

import puredomain.*

case class LessonId(value: String)
case class Member(id: String)

enum Party(val size: Int) {
  case Solo extends Party(1)
  case Pair extends Party(2)
}
```

The first import turns on Scala's [safe mode](./getting-started.md#no-side-effects) for this file. We'll put the commands and the reasons for rejecting them inside an object called `Lesson`, which we'll define shortly.

```scala
case class AlreadyBooked()
case class NotEnoughRoom(free: Int)
case class NoBooking()

enum Command[+E, +A] {
  case Book(party: Party) extends Command[AlreadyBooked | NotEnoughRoom, Int]
  case Cancel extends Command[NoBooking, Unit]
}
```

In `Command[E, A]`, `E` tells us why the club might reject the request and `A` is the reply if it accepts. The `|` in `Book` means either `AlreadyBooked` or `NotEnoughRoom`. The `Int` is the number of places left after the booking. A successful cancellation has no further information to return, so its reply is `Unit`.

## What do we need to remember?

A count of free places would tell us whether there's room for Ben and his friend. But when Ann cancels, how many places should we give back? And how do we know she has a booking at all?

We can answer all three questions if we keep the bookings of one lesson in a map, with the member who booked as the key. This is the **state** of a lesson.

```scala
case class State(bookings: Map[Member, Party]) {
  def free: Int = 2 - bookings.values.map(_.size).sum
  def book(member: Member, party: Party): State =
    State(bookings.updated(member, party))
  def cancel(member: Member): State = State(bookings.removed(member))
}

def initial: State = State(Map.empty)
```

A new lesson starts with two free places. We calculate `free` from the bookings so there's no separate counter to keep up to date.

## Who decides?

Suppose Ann and Ben book at the same time. If we kept each member's bookings separately, both could see two free places and go ahead. We need one place where we can decide both requests in order.

That's how we choose our **aggregate**, the part of the business that keeps the state and decides what can change it. All the bookings that compete for the same places belong to one lesson. Bookings for different lessons can go ahead independently.

```scala
object Lesson extends Aggregate[LessonId, Member] {
  // The rejection types, Command, State and initial go here.

  // We'll add the events and rules here too.
}
```

Each `LessonId` identifies one instance of `Lesson`. PureDomain guarantees the same result as if the requests for that lesson came one after the other. If Ann gets the first place, Ben's request sees only one place left.

The second type, `Member`, is the **context** the application supplies with each request. That's why `Cancel` needs no arguments. It cancels the booking of the member making the request.

### Deciding a command

When the club accepts a booking, we want to update the member's list of lessons and send a confirmation. The lesson tells the rest of the system what happened by emitting an **event**. Define the two events inside `Lesson`.

```scala
enum Event {
  case Booked(member: Member, party: Party)
  case Cancelled(member: Member)
}
```

The difference between `Book` and `Booked` matters for Ben. He can ask to book at any time. We only want to email him if he gets the places.

Inside `Lesson`, `handle` decides each request using the current `state` and the member in `context`. Each `ensure` rejects the command with the given reason if its condition is false.

```scala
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
```

Follow Ann's request through `Book`. Both conditions pass, `update` adds her booking and `emit` records that she booked. The last line reads the updated state, so Ann gets back `1`.

For Ben, the second `ensure` fails. He gets `NotEnoughRoom(1)`. A rejected command leaves the state unchanged and emits no events.

## Can we overbook a lesson?

Suppose the club originally took only individual bookings, and `Book` checked that `state.free > 0`. Then we added pairs and forgot to change that check. A test that books a pair into an empty lesson would still pass.

We can state the club's promise independently of how we decide a booking. An **invariant** is a condition that must always hold. Add this one to `Lesson`.

```scala
override val invariants = List(
  onState("at most two players per lesson")(_.free >= 0)
)
```

In `ClubSpec.test.scala`, ask the testkit to find a way to break the invariant. Starting from an empty lesson, `check` tries sequences of commands. It derives the commands from `Command` and `Party`.

```scala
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

  // More tests below.
}
```

The two `given` definitions are optional. The testkit can derive samples for `LessonId` and `Member` too. We supply our own so the report uses Saturday, Ann and Ben.

Run `scala test .` in the project directory. The test should pass. Now replace `state.free >= party.size` with `state.free > 0` in `Club.scala` and run it again. Here's what `check` finds with the old rule.

```
Lesson LessonId(Saturday) breaks "at most two players per lesson" after 2 commands:
     State(Map())
  1. Member(Ann): Book(Solo) → State(Map(Member(Ann) -> Solo))
  2. Member(Ben): Book(Pair) → State(Map(Member(Ann) -> Solo, Member(Ben) -> Pair))
```

We didn't tell `check` who should book first or how many places to ask for. It found the shortest way to put three players in the lesson.

Restore `state.free >= party.size` and run the tests again. With these samples, `check` reaches six states and finds no violation. There's one empty lesson, four ways for a single member to book (Ann or Ben, alone or with a friend) and one way for both members to book (two solos).

`check` only explores states the samples can reach. For larger models it can also stop at a limit on the number of states.

## Which lessons have I booked?

Ann wants to see all her lessons on one screen. Our bookings are organised by lesson, and she wants to look them up by member. A **view** can keep that list for her as bookings come in. Add `MyLessons` to `Club.scala`, outside `Lesson`.

```scala
object MyLessons extends View[Member, Set[LessonId]] {
  def initial = Set.empty[LessonId]

  val on = from(Lesson) {
    case (id, Lesson.Event.Booked(member, _)) => update(member)(_ + id)
    case (id, Lesson.Event.Cancelled(member)) => update(member)(_ - id)
  }
}
```

`from(Lesson)` gives us the id of the lesson with each event. `update(member)` selects whose set of lessons to change. Ann's set starts empty, gains Saturday when she books and loses it when she cancels.

In an application, the runtime updates the view in the background, so it may be a little behind. The lesson still makes every booking decision using its own state.

## How do we send a confirmation?

We can use the same `Booked` event to send an email. A **policy** describes what to do when something happens. Add the policy and its `Mail` interface to `Club.scala` alongside `MyLessons`.

```scala
object ConfirmBookings extends Policy(Mail) {
  val on = from(Lesson) {
    case (id, Lesson.Event.Booked(member, party)) =>
      Mail.confirm(member, id, party)
  }
}
```

The policy ignores events that don't match any case, so cancelling a booking sends no email. A policy can also send commands to aggregates.

`Mail` is a **capability**, an operation the application provides to the policy. We describe it in the domain so the rules don't have to know how to send email.

```scala
trait Mail {
  def confirm(member: Member, lesson: LessonId, party: Party)(using CallKey): Unit
}

object Mail extends Capability[Mail]
```

If the application crashes after sending the email, the runtime may try the policy again. Each attempt gets the same `CallKey`. If the email provider accepts an idempotency key, the application can pass along the `key` field of that `CallKey`. The provider can then recognise a retry and skip the duplicate email.

## Trying it together

Finish `Club.scala` with a **model** that lists the parts that run together. The aggregate goes in the first set of parentheses, then the view and policy that receive its events.

```scala
val Club = Model(Lesson)(MyLessons, ConfirmBookings)
```

You can now see the whole club at once. `Club.mermaid` returns this diagram as [Mermaid](https://mermaid.js.org) text, which GitHub can render.

<img src="./images/club.svg" width="586" style="margin: 1.5rem auto" alt="Lesson sends its events to the MyLessons view and to the ConfirmBookings policy, which calls the Mail capability." />

`Lesson.check()` explored the rules of a single lesson. Let's now test what Ann and Ben see. `TestRuntime` runs the model in memory. Add `import puredomain.CallKey` at the top of `ClubSpec.test.scala`. Inside `ClubSpec`, add an implementation of `Mail` that records each confirmation.

```scala
class FakeMail extends Mail {
  var sent = List.empty[(Member, LessonId, Party)]

  def confirm(member: Member, lesson: LessonId, party: Party)(using CallKey): Unit =
    sent = sent :+ (member, lesson, party)
}
```

Add a second test in `ClubSpec`. Ann books first, Ben tries to book a pair and Ann cancels. Only then can Ben book both places.

```scala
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
```

`send` returns the reply in a `Right` or the rejection in a `Left`. `read` looks up a member's lessons in the view. The test runtime handles each booking's events before `send` returns, so we can check the lessons and confirmations straight away.

Run `scala test .` again. Both tests should pass. Saturday has moved from Ann's list to Ben's. The club has sent two confirmations, one for each successful booking.

## The complete example

:::: details Show the files

Put these three files in one directory and run `scala test .` there.

::: code-group

```scala [Club.scala]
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

object MyLessons extends View[Member, Set[LessonId]] {
  def initial = Set.empty[LessonId]

  val on = from(Lesson) {
    case (id, Lesson.Event.Booked(member, _)) => update(member)(_ + id)
    case (id, Lesson.Event.Cancelled(member)) => update(member)(_ - id)
  }
}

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

```scala [project.scala]
//> using scala 3.10.1
//> using dep com.github.ghostdogpr::puredomain-core:@VERSION@
//> using test.dep com.github.ghostdogpr::puredomain-testkit:@VERSION@
//> using test.dep org.scalameta::munit:1.3.7
```

:::

::::

## Next steps

### Try it yourself

Suppose Ann sends `Book(Party.Solo)` twice for Saturday. What should happen the second time? Add a test that checks the reply, her list of lessons and the number of confirmations. Which of those would change if you removed the first `ensure` in `Book`?

::: details What should I see?
With the rule in place, the second request returns `Left(Lesson.AlreadyBooked())`. Without it, Ann gets `Right(1)` and a second confirmation.

Her list still shows Saturday once. The second booking replaces the first one in the map, and adding the same lesson to a set twice leaves the set unchanged.

`Lesson.check()` still passes because the second `ensure` keeps the lesson within its capacity of two players. The test catches the duplicate booking by checking the reply and the emails.
:::

### Further reading

- To explore what a lesson can do when it receives a command, see [Aggregates](./aggregates.md).
- To follow a booking after the lesson accepts it, see [Events and views](./events-and-views.md) and [Policies](./policies.md).
- To choose the samples and limits for `check`, see [Invariants](./invariants.md).
