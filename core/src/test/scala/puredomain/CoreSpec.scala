package puredomain

import java.time.{Instant, LocalDate}

import puredomain.internal.Call

object Points extends EventSourced[String, Unit] {
  final case class State(balance: Int)
  final case class NotEnough(balance: Int)
  enum Event           { case Earned(points: Int, at: Instant); case Spent(points: Int) }
  enum Command[+E, +A] {
    case Earn(points: Int)  extends Command[Nothing, Int]
    case Spend(points: Int) extends Command[NotEnough, Int]
  }

  def initial: State = State(0)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Earn(points)  =>
      emit(Event.Earned(points, now))
      state.balance
    case Command.Spend(points) =>
      ensure(state.balance >= points, NotEnough(state.balance))
      emit(Event.Spent(points))
      state.balance
  }

  def evolve(state: State, event: Event): State = event match {
    case Event.Earned(points, _) => State(state.balance + points)
    case Event.Spent(points)     => State(state.balance - points)
  }

  override val invariants = List(
    onState("the balance is never negative")(_.balance >= 0),
    onState("the balance divides 100")(100 % _.balance == 0)
  )
}

object Parcel extends StateMachine[String, Unit] {
  enum State   { case Waiting; case Packed(items: Int); case Shipped }
  enum Error   { case Empty                                          }
  enum Command { case Pack(items: Int); case Ship                    }
  import Command.*
  import Error.*
  import State.*

  val machine = states(Waiting) {
    case Waiting   => {
      case Pack(items) =>
        ensure(items > 0, Empty)
        schedule(after = 2.days)(Ship)
        Packed(items)
    }
    case Packed(_) => { case Ship => Shipped }
  }
}

object LastEarned extends View[String, Option[Instant]] {
  def initial = None
  val on      = from(Points) { case (member, Points.Event.Earned(_, _)) => set(member)(Some(time + 1.hour)) }
}

trait Mailer {
  def mail(member: String)(using CallKey): Unit
}
object Mailer extends Capability[Mailer]

object `Don't forget` extends Policy(Mailer) {
  val on = from(Points) { case (member, Points.Event.Spent(_)) => Mailer.mail(member) }
}

class CoreSpec extends munit.FunSuite {
  private val now  = Instant.parse("2026-01-31T23:30:00.123Z")
  private val call = new Call((), "ann", now)

  // The results of <, <=, > and >= for a value that is before another one, equal to it and after it.
  private val Compared = List((true, true, false, false), (false, true, false, true), (false, false, true, true))

  private def decide[D <: Decider { type Id = String; type Context = Unit }, E, A](request: Request[D, E, A])(state: request.aggregate.State) =
    request.aggregate.run(state, call)(request.decision.decide)

  private def handle[R](on: Subscriber.Sources[? <: Subscriber.Source[R]], event: Points.Event): R =
    on.all.head.handle.asInstanceOf[((String, Points.Event)) => R](("ann", event))

  test("an event-sourced aggregate accepts and rejects commands") {
    val earned = decide(Points("ann", Points.Command.Earn(5)))(Points.initial)
    assertEquals(earned.outcome, Right(5))
    assertEquals(earned.events, Vector(Points.Event.Earned(5, now)))
    val spent  = decide(Points("ann", Points.Command.Spend(6)))(earned.after)
    assertEquals(spent.outcome, Left(Points.NotEnough(5)))
    assertEquals(spent.after, Points.State(5))
  }

  test("a broken invariant is reported, even when it throws") {
    assertEquals(Points.brokenInvariants(Left(Points.State(-1))).map(_.rules), Some("\"the balance is never negative\""))
    assert(Points.brokenInvariants(Left(Points.State(0))).exists(_.cause.isDefined))
  }

  test("a state machine follows its transitions") {
    import Parcel.{Command, Error, NotAllowed, State}
    val packed = decide(Parcel("p", Command.Pack(2)))(Parcel.initial)
    assertEquals(packed.after, State.Packed(2))
    assertEquals(packed.deadlines.map(d => (d.after, d.command)), Vector((2.days, Command.Ship)))
    assertEquals(decide(Parcel("p", Command.Pack(0)))(Parcel.initial).outcome, Left(Error.Empty))
    assertEquals(decide(Parcel("p", Command.Ship))(Parcel.initial).outcome, Left(NotAllowed(State.Waiting, Command.Ship)))
  }

  test("instants and dates are compared, moved and counted with operators") {
    val (first, last) = (LocalDate.parse("2026-01-31"), LocalDate.parse("2026-03-01"))
    assertEquals((now + 2.hours, now - 2.hours), (Instant.parse("2026-02-01T01:30:00.123Z"), Instant.parse("2026-01-31T21:30:00.123Z")))
    assertEquals(List(now - 1.second, now, now + 1.second).map(at => (at < now, at <= now, at > now, at >= now)), Compared)
    assertEquals(List(first.minusDays(1), first, last).map(day => (day < first, day <= first, day > first, day >= first)), Compared)
    assertEquals((first.daysUntil(last), last.daysUntil(first)), (29L, -29L))
  }

  test("durations are computed from instants, combined and compared with operators") {
    assertEquals((now - (now - 90.minutes), now - (now + 1.second)), (90.minutes, 0.seconds - 1.second))
    assertEquals((1.hour + 30.minutes, 1.hour - 30.minutes, 30.minutes * 2), (90.minutes, 30.minutes, 1.hour))
    assertEquals(List(1.minute, 1.hour, 1.day).map(time => (time < 1.hour, time <= 1.hour, time > 1.hour, time >= 1.hour)), Compared)
  }

  test("a state machine is drawn as a diagram") {
    assertEquals(
      Parcel.mermaid,
      """stateDiagram-v2
        |  direction LR
        |  [*] --> Waiting
        |  Waiting --> Packed : Pack
        |  Packed --> Shipped : Ship
        |  Shipped --> [*]
        |  classDef active fill:#cfe2f7,stroke:#4a7fb5,color:#1d1a16
        |  classDef final fill:#bfe3b4,stroke:#4a8b35,color:#1d1a16
        |  class Waiting, Packed active
        |  class Shipped final""".stripMargin
    )
  }

  test("a diagram escapes the names that Mermaid can't read") {
    val graph = Graph("LRU", List("LRU", "Note"), List(Graph.Transition("LRU", "Set[Int](1)", List("Note"), List("direction  x"))))
    assertEquals(
      graph.mermaid,
      """stateDiagram-v2
        |  direction LR
        |  state "LRU" as s0
        |  state "Note" as s1
        |  [*] --> s0
        |  s0 --> s1 : Set[Int#93;(1) [direction#32;x]
        |  s1 --> [*]
        |  classDef active fill:#cfe2f7,stroke:#4a7fb5,color:#1d1a16
        |  classDef final fill:#bfe3b4,stroke:#4a8b35,color:#1d1a16
        |  class s0 active
        |  class s1 final""".stripMargin
    )
  }

  test("a model is drawn as a diagram with the names of its objects") {
    val nodes = Model(Points)(LastEarned, `Don't forget`).mermaid.linesIterator.slice(1, 5).toList
    assertEquals(
      nodes,
      List(
        "  Points[\"Points<br><small>aggregate</small>\"]:::aggregate",
        "  LastEarned[\"LastEarned<br><small>view</small>\"]:::view",
        "  s2{{\"Don't forget<br><small>policy</small>\"}}:::policy",
        "  Mailer([\"Mailer<br><small>capability</small>\"]):::capability"
      )
    )
  }

  test("a view folds events with their time") {
    val changes = handle(LastEarned.on, Points.Event.Earned(5, now))(EventId(now, "1"))
    assertEquals(changes.map(_.map((key, change) => (key, change(None)))), Some(Vector(("ann", Some(Instant.parse("2026-02-01T00:30:00.123Z"))))))
  }

  test("a policy calls the implementation of its capability") {
    var mailed = List.empty[String]
    val mailer = new Mailer { def mail(member: String)(using key: CallKey): Unit = mailed ::= s"$member ${key.key}" }
    val job    = new Policy.Job[Any] {
      def send[E, A](request: Request[?, E, A], context: request.aggregate.Context): Either[E, A] = fail("nothing is sent")
      def key: CallKey                                                                            = CallKey("k-1")
      def isOpen: Boolean                                                                         = true
      def implementation[T](capability: Capability[T]): T                                         =
        capability.find(List("not a mailer", mailer)).getOrElse(fail("no implementation"))
    }
    assert(handle(`Don't forget`.on, Points.Event.Spent(1))(job))
    assertEquals(mailed, List("ann k-1"))
  }
}
