package puredomain

import java.time.Instant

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
  val on      = from(Points) { case (member, Points.Event.Earned(_, _)) => at(member)(_ => Some(time + 1.hour)) }
}

trait Mailer {
  def mail(member: String)(using CallKey): Unit
}
object Mailer extends Capability[Mailer]

object Thanks extends Policy[Mailer] {
  val on = from(Points) { case (member, Points.Event.Spent(_)) => Mailer.mail(member) }
}

// The other tests of core are in testkitTests, which only run on the JVM.
class CoreSpec extends munit.FunSuite {
  private val now  = Instant.parse("2026-01-31T23:30:00.123Z")
  private val call = new Call((), "ann", now)

  private def decide[D <: Decider { type Id = String; type Context = Unit }, E, A](request: Request[D, E, A])(state: request.aggregate.State) =
    request.aggregate.run(state, call)(request.decide)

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

  test("a state machine is drawn as a diagram") {
    assertEquals(
      Parcel.mermaid,
      """stateDiagram-v2
        |  direction LR
        |  [*] --> Waiting
        |  Waiting --> Packed : Pack / ✗ Empty
        |  Packed --> Shipped : Ship
        |  Shipped --> [*]""".stripMargin
    )
  }

  test("a diagram escapes the names that Mermaid can't read") {
    val graph = Graph("LRU", List("LRU", "Note"), List(Graph.Transition("LRU", "Set[Int](1)", List("Note"), Nil, List("direction  x"))))
    assertEquals(
      graph.mermaid,
      """stateDiagram-v2
        |  direction LR
        |  state "LRU" as s0
        |  state "Note" as s1
        |  [*] --> s0
        |  s0 --> s1 : Set[Int#93;(1) [direction#32;x]
        |  s1 --> [*]""".stripMargin
    )
  }

  test("a view folds events with their time") {
    val changes = handle(LastEarned.on, Points.Event.Earned(5, now))(now)
    assertEquals(changes.map(_.map((key, change) => (key, change(None)))), Some(Vector(("ann", Some(Instant.parse("2026-02-01T00:30:00.123Z"))))))
  }

  test("a policy calls the implementation of its capability") {
    var mailed   = List.empty[String]
    val mailer   = new Mailer { def mail(member: String)(using key: CallKey): Unit = mailed ::= s"$member ${key.key}" }
    val job      = new Policy.Job {
      def send[E, A](request: Request[?, E, A], context: request.aggregate.Context, key: CallKey): Either[E, A] = fail("nothing is sent")
      def key: CallKey                                                                                          = CallKey("k-1")
      def isOpen: Boolean                                                                                       = true
    }
    val provided = Thanks.needs.provide(List("not a mailer", mailer)).fold(missing => fail(s"$missing"), identity)
    assert(handle(Thanks.on, Points.Event.Spent(1))(provided, job))
    assertEquals(mailed, List("ann k-1"))
    assertEquals(Thanks.needs.provide(Nil).left.map(_.size), Left(1))
  }
}
