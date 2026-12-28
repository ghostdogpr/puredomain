package fixtures

import puredomain.*
import puredomain.testkit.*

class StateMachinesSpec extends munit.FunSuite {
  import Order.Command.*
  import Order.Error.*
  import Order.State.*

  private val order = "42"
  private val tea   = Item("tea", 3)
  private val mug   = Item("mug", 5)

  private def newOrders() = TestRuntime(Orders)

  test("a state machine goes from state to state with each command it accepts, and answers queries in any state, including a final one") {
    val runtime = newOrders()
    assertEquals(runtime.state(Order, order), Draft(Nil))
    assertEquals(runtime.query(Order.trackingCode(order)), Left(Order.NotShipped))
    List(AddItem(tea), AddItem(mug), Place, Pay(8), Ship("track"), Deliver).foreach { command =>
      assertEquals(runtime.send(Order(order, command)), Right(()))
    }
    assertEquals(runtime.query(Order.trackingCode(order)), Right("track"))
    assertEquals(runtime.state(Order, order), Delivered(8, "track"))
  }

  test("a command that the current state doesn't accept is not allowed, and a final state accepts none") {
    val runtime = newOrders()
    assertEquals(runtime.send(Order(order, Ship("track"))), Left(Order.NotAllowed(Draft(Nil), Ship("track"))))
    runtime.send(Order(order, Cancel("changed my mind")))
    assertEquals(runtime.send(Order(order, AddItem(tea))), Left(Order.NotAllowed(Cancelled("changed my mind"), AddItem(tea))))
    assertEquals(runtime.state(Order, order), Cancelled("changed my mind"))
  }

  test("a transition rejects a command with an error, which leaves the state unchanged") {
    val runtime = newOrders()
    assertEquals(runtime.send(Order(order, Place)), Left(EmptyOrder))
    runtime.send(Order(order, AddItem(tea)))
    runtime.send(Order(order, Place))
    assertEquals(runtime.send(Order(order, Pay(2))), Left(WrongAmount(3, 2)))
    assertEquals(runtime.state(Order, order), Placed(List(tea), 3))
  }

  test("a transition may go to one of several states") {
    val runtime = newOrders()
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
    assert(Job.mermaid.linesIterator.contains("  Running --> Paused : Pause [otherwise]"))
  }

  test("a transition that returns the current state stays in it") {
    import Job.Command.*, Job.State.*
    val runtime = TestRuntime(Jobs)
    assertEquals(runtime.send(Job("a", Pause)), Right(()))
    assertEquals(runtime.state(Job, "a"), Queued)
    List(Start, Advance(10), Pause).foreach(command => runtime.send(Job("b", command)))
    assertEquals(runtime.send(Job("b", Pause)), Right(()))
    assertEquals(runtime.state(Job, "b"), Paused(10))
  }

  test("a state machine without a final state goes round as long as commands come, and its diagram has no end and no final state") {
    import Card.Command.*, Card.State.*
    val runtime = TestRuntime(Loyalty)
    List(Block("lost"), Unblock, Block("stolen")).foreach(command => assertEquals(runtime.send(Card("ann", command)), Right(())))
    assertEquals(runtime.state(Card, "ann"), Blocked("stolen"))
    assertEquals(runtime.send(Card("ann", Block("lost"))), Left(Card.NotAllowed(Blocked("stolen"), Block("lost"))))
    assertEquals(
      Card.mermaid,
      """stateDiagram-v2
        |  direction LR
        |  [*] --> Active
        |  Active --> Blocked : Block
        |  Blocked --> Active : Unblock
        |  classDef active fill:#cfe2f7,stroke:#4a7fb5,color:#1d1a16
        |  classDef final fill:#bfe3b4,stroke:#4a8b35,color:#1d1a16
        |  class Active, Blocked active""".stripMargin
    )
  }

  test("a command whose case has a guard that doesn't hold is not allowed") {
    import Ticket.Command.*
    val runtime = TestRuntime(Helpdesk)
    assertEquals(runtime.send(Ticket(1, Assign("")), Agent("bob")), Left(Ticket.NotAllowed(Ticket.State.Open, Assign(""))))
    runtime.send(Ticket(1, Assign("ann")), Agent("bob"))
    assertEquals(runtime.send(Ticket(1, Assign("ann")), Agent("bob")), Left(Ticket.Error.AlreadyAssigned("ann")))
  }

  test("a diagram has the transitions that change the state with their guards, and not those that stay in it or always reject") {
    assertEquals(
      Order.mermaid,
      """stateDiagram-v2
        |  direction LR
        |  [*] --> Draft
        |  Draft --> Placed : Place
        |  Placed --> Paid : Pay
        |  Draft --> Cancelled : Cancel
        |  Placed --> Cancelled : Cancel
        |  Paid --> Shipped : Ship
        |  Paid --> Refunded : Refund
        |  Shipped --> Delivered : Deliver
        |  Delivered --> [*]
        |  Cancelled --> [*]
        |  Refunded --> [*]
        |  classDef active fill:#cfe2f7,stroke:#4a7fb5,color:#1d1a16
        |  classDef final fill:#bfe3b4,stroke:#4a8b35,color:#1d1a16
        |  class Draft, Placed, Paid, Shipped active
        |  class Delivered, Cancelled, Refunded final""".stripMargin
    )
    assertEquals(
      Ticket.mermaid.linesIterator.filter(_.contains(" : Assign")).toList,
      List("  Open --> Assigned : Assign [agent.nonEmpty]")
    )
  }

  test("a diagram whose states are all final has no active state") {
    val lines = puredomain.Graph("Done", List("Done"), Nil).mermaid.linesIterator.toList
    assertEquals(lines.filter(_.startsWith("  class ")), List("  class Done final"))
  }

  test("a diagram ends at a state that the machine never leaves, even if it still accepts commands") {
    val runtime = TestRuntime(Model(Parking))
    List(Parking.Command.Pay, Parking.Command.Refund(5)).foreach(command => assertEquals(runtime.send(Parking("a", command)), Right(())))
    assertEquals(runtime.state(Parking, "a"), Parking.State.Paid(refunded = 5))
    assertEquals(
      Parking.mermaid.linesIterator.filter(line => line.contains("-->") || line.startsWith("  class ")).toList,
      List("  [*] --> Open", "  Open --> Paid : Pay", "  Paid --> [*]", "  class Open active", "  class Paid final")
    )
  }

  test("the graph has the targets of each transition, and none for one that always rejects") {
    assertEquals(
      Order.machine.graph.transitions.map(t => (t.from, t.command, t.to)),
      List(
        ("Draft", "AddItem", List("Draft")),
        ("Draft", "Place", List("Placed")),
        ("Placed", "Pay", List("Paid")),
        ("Draft", "Cancel", List("Cancelled")),
        ("Placed", "Cancel", List("Cancelled")),
        ("Paid", "Ship", List("Shipped")),
        ("Paid", "Refund", List("Refunded", "Paid")),
        ("Shipped", "Deliver", List("Delivered")),
        ("Shipped", "Cancel", Nil)
      )
    )
  }

  test("a nested pattern gives its values by position or by name, whatever the order of the names") {
    import Cake.Command.*, Cake.State.*
    val runtime = TestRuntime(Bakery)
    List(Carry -> "ann, floor 3", Deliver -> "ann, floor 3", Serve -> "2 layers", Split -> "4 slices each").zipWithIndex.foreach {
      case ((command, note), id) =>
        assertEquals(runtime.send(Cake(id, command)), Right(()))
        assertEquals(runtime.state(Cake, id), Gone(note))
    }
  }

  test("a condition has only the fields that restrict the case, each by its path and as it is written") {
    assertEquals(
      Cake.machine.graph.transitions.map(t => t.command -> t.conditions),
      List(
        "Carry"   -> List("customer.address.floor = Some(floor)"),
        "Deliver" -> List("customer.address.floor = Some(floor)"),
        "Serve"   -> List("size.slices = 8"),
        "Return"  -> List("size.layers = 1 | 2 && payment = Card(_)"),
        "Taste"   -> List("size.layers = 0 || size.slices = 0"),
        "Remind"  -> List("payment: Invoice"),
        "Share"   -> List("size.slices = Even()"),
        "Split"   -> List("size.slices = Halves(half = half)"),
        "Light"   -> List("candles = 0")
      )
    )
  }

  test("a pattern that looks into more than the fields of a case class restricts its case, so the next one applies") {
    final case class Dough(grams: Int) { def _2: Int = grams % 2 }
    object Oven extends StateMachine[Int, Unit] {
      enum State   {
        case Resting(dough: Dough)
        case Baked
      }
      enum Command {
        case Bake
      }
      val machine = states(State.Resting(Dough(3))) {
        case State.Resting(Dough(_, 0)) => { case Command.Bake => State.Baked }
        case State.Resting(_)           => { case Command.Bake => state }
      }
    }
    assertEquals(Oven.machine.graph.transitions.map(_.conditions), List(List("dough = Dough(_, 0)"), Nil))
  }

  test("the text of a label is escaped for Mermaid") {
    val conditions = List("a; b: #1", "f(_) * 2", "`owner`", "Set[Int](1)", "\"ann@acme.com\"", "\"$$~a~$$\"", "direction LR")
    val switch     = puredomain.Graph.Transition("Off", "Switch", List("On"), conditions)
    val label      =
      "Switch [a#59; b#58; #35;1, f(#95;) #42; 2, #96;owner#96;, Set[Int#93;(1), #34;ann#64;acme.com#34;, #34;#36;#36;#126;a#126;#36;#36;#34;, direction#32;LR]"
    assertEquals(puredomain.Graph("Off", List("Off", "On"), List(switch)).mermaid.linesIterator.toList.lift(3), Some(s"  Off --> On : $label"))
  }

  test("a state whose name is a word or an id of Mermaid is declared with an id") {
    // Mermaid draws _Muted_ in italics, and misreads the LR of LRU after a line that ends with "direction".
    for (name <- List("Note", "root", "root_start", "_Muted_", "LRU", "TDesk")) {
      val graph = puredomain.Graph(name, List(name, "Noted"), List(puredomain.Graph.Transition(name, "Save", List("Noted"), Nil)))
      assert(graph.mermaid.linesIterator.contains(s"  state \"${name.replace("_", "#95;")}\" as s0"), graph.mermaid)
      assert(graph.mermaid.linesIterator.contains("  s0 --> Noted : Save"), graph.mermaid)
    }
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
        |  Published --> [*]
        |  classDef active fill:#cfe2f7,stroke:#4a7fb5,color:#1d1a16
        |  classDef final fill:#bfe3b4,stroke:#4a8b35,color:#1d1a16
        |  class Draft, s1, s2 active
        |  class Published final""".stripMargin
    )
  }

  test("a state machine declared in a method goes from state to state like any other, and reads the method's values") {
    def explorePlayer(tracks: Int): String = {
      object Player extends StateMachine[String, Unit] {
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
      assert(Player.mermaid.contains("Playing --> Done : Stop"), Player.mermaid)
      Player.explore().summary
    }
    // The samples of tracks are 0, 1, 2, -1 and the smallest Int.
    assertEquals(explorePlayer(tracks = 0), "Player a: reached 5 states with the supplied samples. No new states after 2 commands.")
    assertEquals(explorePlayer(tracks = 2), "Player a: reached 7 states with the supplied samples. No new states after 2 commands.")
  }
}

object Parking extends StateMachine[String, Unit] {
  enum State   {
    case Open
    case Paid(refunded: Int)
  }
  enum Command {
    case Pay
    case Refund(amount: Int)
  }
  val machine = states(State.Open) {
    case State.Open           => { case Command.Pay => State.Paid(refunded = 0) }
    case State.Paid(refunded) => { case Command.Refund(amount) => State.Paid(refunded + amount) }
  }
}
