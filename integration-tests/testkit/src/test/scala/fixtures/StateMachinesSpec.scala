package fixtures

import crucible.*
import crucible.testkit.*

class StateMachinesSpec extends munit.FunSuite {
  import Order.Command.*
  import Order.Error.*
  import Order.State.*

  private val order = "42"
  private val tea   = Item("tea", 3)
  private val mug   = Item("mug", 5)

  test("a state machine goes from state to state with each command it accepts, and answers queries in any state, including a final one") {
    val runtime = TestRuntime(Orders)
    assertEquals(runtime.state(Order, order), Draft(Nil))
    assertEquals(runtime.query(Order.trackingCode(order)), Left(Order.NotShipped))
    List(AddItem(tea), AddItem(mug), Place, Pay(8), Ship("track"), Deliver).foreach { command =>
      assertEquals(runtime.send(Order(order, command)), Right(()))
    }
    assertEquals(runtime.query(Order.trackingCode(order)), Right("track"))
    assertEquals(runtime.state(Order, order), Delivered(8, "track"))
  }

  test("a command that the current state doesn't accept is not allowed, and a final state accepts none") {
    val runtime = TestRuntime(Orders)
    assertEquals(runtime.send(Order(order, Ship("track"))), Left(Order.NotAllowed(Draft(Nil), Ship("track"))))
    runtime.send(Order(order, Cancel("changed my mind")))
    assertEquals(runtime.send(Order(order, AddItem(tea))), Left(Order.NotAllowed(Cancelled("changed my mind"), AddItem(tea))))
    assertEquals(runtime.state(Order, order), Cancelled("changed my mind"))
  }

  test("a transition rejects a command with an error, which leaves the state unchanged") {
    val runtime = TestRuntime(Orders)
    assertEquals(runtime.send(Order(order, Place)), Left(EmptyOrder))
    runtime.send(Order(order, AddItem(tea)))
    runtime.send(Order(order, Place))
    assertEquals(runtime.send(Order(order, Pay(2))), Left(WrongAmount(3, 2)))
    assertEquals(runtime.state(Order, order), Placed(List(tea), 3))
  }

  test("a command that the case of the state doesn't accept falls through to the next case matching the state") {
    val runtime = TestRuntime(Orders)
    List(AddItem(tea), Place).foreach(command => runtime.send(Order(order, command)))
    assertEquals(runtime.send(Order(order, Cancel("too slow"))), Right(()))
    assertEquals(runtime.state(Order, order), Cancelled("too slow"))
  }

  test("a transition may go to one of several states") {
    val runtime = TestRuntime(Orders)
    List(AddItem(mug), Place, Pay(5), Refund(2)).foreach(command => runtime.send(Order(order, command)))
    assertEquals(runtime.state(Order, order), Paid(List(mug), 5, 2))
    assertEquals(runtime.send(Order(order, Refund(4))), Left(InvalidRefund(4, 3)))
    runtime.send(Order(order, Refund(3)))
    assertEquals(runtime.state(Order, order), Refunded(5))
  }

  test("a transition that several states share applies in each of them, and reads the context and the id") {
    import Ticket.Command.*, Ticket.State.*
    val runtime = TestRuntime(Helpdesk)
    runtime.send(Ticket(1, Assign("ann")), Agent("bob"))
    assertEquals(runtime.send(Ticket(1, Close), Agent("ann")), Right(()))
    assertEquals(runtime.state(Ticket, 1), Closed(1, "ann"))
    assertEquals(runtime.send(Ticket(2, Close), Agent("bob")), Right(()))
    assertEquals(runtime.state(Ticket, 2), Closed(2, "bob"))
  }

  test("a transition calls a rule, which reads the state, the context and the id and may reject the command") {
    import Ticket.Command.*, Ticket.State.*
    val runtime = TestRuntime(Helpdesk)
    runtime.send(Ticket(1, Assign("ann")), Agent("bob"))
    assertEquals(runtime.send(Ticket(1, Close), Agent("bob")), Left(Ticket.Error.NotAssignee(1, "bob")))
    assertEquals(runtime.state(Ticket, 1), Assigned("ann"))
  }

  test("a transition shared by a group of states or by every state that a case names applies in each of them, and in no final state") {
    import Job.Command.*, Job.State.*
    val runtime = TestRuntime(Jobs)
    List(Start, Advance(40)).foreach(command => runtime.send(Job("a", command)))
    assertEquals(runtime.send(Job("a", Fail("disk full"))), Right(()))
    assertEquals(runtime.state(Job, "a"), Failed("disk full"))
    List(Start, Advance(10), Pause).foreach(command => runtime.send(Job("b", command)))
    assertEquals(runtime.send(Job("b", Fail("disk full"))), Left(Job.NotAllowed(Paused(10), Fail("disk full"))))
    assertEquals(runtime.send(Job("b", Cancel)), Right(()))
    assertEquals(runtime.send(Job("b", Cancel)), Left(Job.NotAllowed(Cancelled, Cancel)))
  }

  test("a case whose pattern matches some values of a state applies to those, and the next case to the others") {
    import Job.Command.*, Job.State.*
    val runtime = TestRuntime(Jobs)
    List(Start, Pause).foreach(command => runtime.send(Job("a", command)))
    assertEquals(runtime.state(Job, "a"), Queued)
    List(Start, Advance(10), Pause).foreach(command => runtime.send(Job("b", command)))
    assertEquals(runtime.state(Job, "b"), Paused(10))
  }

  test("a transition that returns the current state stays in it") {
    import Job.Command.*, Job.State.*
    val runtime = TestRuntime(Jobs)
    assertEquals(runtime.send(Job("a", Pause)), Right(()))
    assertEquals(runtime.state(Job, "a"), Queued)
    List(Start, Advance(10), Pause, Pause).foreach(command => runtime.send(Job("b", command)))
    assertEquals(runtime.state(Job, "b"), Paused(10))
    assert(Job.mermaid.linesIterator.contains("  Paused --> Paused : Pause"))
  }

  test("the final states of a graph are those that no case names") {
    assertEquals(Job.machine.graph.finalStates.toSet, Set("Finished", "Failed", "Cancelled"))
  }

  test("a command whose case has a guard that doesn't hold is not allowed") {
    import Ticket.Command.*
    val runtime = TestRuntime(Helpdesk)
    assertEquals(runtime.send(Ticket(1, Assign("")), Agent("bob")), Left(Ticket.NotAllowed(Ticket.State.Open, Assign(""))))
    runtime.send(Ticket(1, Assign("ann")), Agent("bob"))
    assertEquals(runtime.send(Ticket(1, Assign("ann")), Agent("bob")), Left(Ticket.Error.AlreadyAssigned("ann")))
  }

  test("the graph is drawn in Mermaid with its transitions, guards and rejections, and a transition that only rejects as a note") {
    assertEquals(
      Order.mermaid,
      """stateDiagram-v2
        |  direction LR
        |  [*] --> Draft
        |  Draft --> Draft : AddItem / ✗ InvalidPrice
        |  Draft --> Placed : Place / ✗ EmptyOrder
        |  Placed --> Paid : Pay / ✗ WrongAmount
        |  Draft --> Cancelled : Cancel
        |  Placed --> Cancelled : Cancel
        |  Paid --> Shipped : Ship
        |  Paid --> Refunded : Refund / ✗ InvalidRefund
        |  Paid --> Paid : Refund / ✗ InvalidRefund
        |  Shipped --> Delivered : Deliver
        |  note right of Shipped : Cancel / ✗ AlreadyShipped
        |  Delivered --> [*]
        |  Cancelled --> [*]
        |  Refunded --> [*]""".stripMargin
    )
    assertEquals(
      Ticket.mermaid,
      """stateDiagram-v2
        |  direction LR
        |  [*] --> Open
        |  Open --> Closed : Close / ✗ NotAssignee
        |  Assigned --> Closed : Close / ✗ NotAssignee
        |  Open --> Assigned : Assign [agent.nonEmpty]
        |  Assigned --> Assigned : Assign / ✗ AlreadyAssigned
        |  Closed --> [*]""".stripMargin
    )
  }

  test("several transitions of a command from a state are told apart by their conditions, and the last one is otherwise") {
    assertEquals(
      Job.mermaid.linesIterator.filter(_.startsWith("  Running --> ")).filter(_.contains(": Pause")).toList,
      List("  Running --> Queued : Pause [Running(0)]", "  Running --> Paused : Pause [otherwise]")
    )
  }

  test("the text of a label is escaped for Mermaid") {
    val graph = crucible.Graph("Off", List("Off", "On"), List(crucible.Graph.Transition("Off", "Switch", List("On"), Nil, List("a; b: #1"))))
    assert(graph.mermaid.linesIterator.contains("  Off --> On : Switch [a#59; b#58; #35;1]"))
  }

  test("a state whose name Mermaid can't read is declared with an id and drawn with its name") {
    assertEquals(
      Review.mermaid,
      """stateDiagram-v2
        |  direction LR
        |  state "In review" as s1
        |  state "On hold#58; legal" as s2
        |  [*] --> Draft
        |  Draft --> s1 : Submit [reviewer.nonEmpty && reviewer.length #60; 20]
        |  Draft --> s1 : Submit [otherwise]
        |  s1 --> s2 : Hold
        |  s1 --> Published : Publish
        |  s2 --> Published : Publish
        |  Published --> [*]""".stripMargin
    )
  }

  test("a state machine declared in a method decides commands like any other, and reads the method's values") {
    def play(tracks: Int): Unit = {
      object Player  extends StateMachine[String, Unit] {
        enum State   {
          case Idle
          case Playing(track: Int)
          case Done
        }
        enum Event   {
          case Started(id: String)
        }
        enum Error   {
          case NoSuchTrack
        }
        enum Command {
          case Start(track: Int)
          case Stop
        }
        import Command.*
        import Error.*
        import State.*

        val machine = states(Idle) {
          case Idle       => {
            case Start(track) =>
              ensure(track <= tracks, NoSuchTrack)
              emit(Event.Started(id))
              Playing(track)
          }
          case Playing(_) => { case Stop => Done }
        }
      }
      object Started extends View[String, Int]          {
        def initial = 0
        val on      = from(Player) { case (_, Player.Event.Started(player)) => at(player)(_ + 1) }
      }
      import Player.Command.*, Player.Error.*, Player.State.*
      val runtime = TestRuntime(Model[Unit](Player)(Started))
      assertEquals(runtime.state(Player, "p"), Idle)
      assertEquals(runtime.send(Player("p", Start(tracks + 1))), Left(NoSuchTrack))
      assertEquals(runtime.send(Player("p", Stop)), Left(Player.NotAllowed(Idle, Stop)))
      assertEquals(runtime.send(Player("p", Start(tracks))), Right(()))
      assertEquals(runtime.state(Player, "p"), Playing(tracks))
      assertEquals(runtime.read(Started("p")), 1)
      assertEquals(runtime.send(Player("p", Stop)), Right(()))
      assertEquals(runtime.send(Player("p", Stop)), Left(Player.NotAllowed(Done, Stop)))
      assert(Player.mermaid.contains("Playing --> Done : Stop"), Player.mermaid)
    }
    play(tracks = 3)
    play(tracks = 5)
  }
}
