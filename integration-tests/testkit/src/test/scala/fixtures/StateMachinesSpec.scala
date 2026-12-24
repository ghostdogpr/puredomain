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

  test("a command that the case of the state doesn't accept falls through to the next case matching the state") {
    val runtime = newOrders()
    List(AddItem(tea), Place).foreach(command => runtime.send(Order(order, command)))
    assertEquals(runtime.send(Order(order, Cancel("too slow"))), Right(()))
    assertEquals(runtime.state(Order, order), Cancelled("too slow"))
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
  }

  test("a transition that returns the current state stays in it") {
    import Job.Command.*, Job.State.*
    val runtime = TestRuntime(Jobs)
    assertEquals(runtime.send(Job("a", Pause)), Right(()))
    assertEquals(runtime.state(Job, "a"), Queued)
    List(Start, Advance(10), Pause).foreach(command => runtime.send(Job("b", command)))
    assertEquals(runtime.send(Job("b", Pause)), Right(()))
    assertEquals(runtime.state(Job, "b"), Paused(10))
    assert(Job.mermaid.linesIterator.contains("  Paused --> Paused : Pause"))
  }

  test("the final states of a graph are those that no case names") {
    assertEquals(Job.machine.graph.finalStates.toSet, Set("Finished", "Failed", "Cancelled"))
  }

  test("a state machine without a final state goes round as long as commands come, and its diagram has no end") {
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
        |  Blocked --> Active : Unblock""".stripMargin
    )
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
      List("  Running --> Queued : Pause [done = 0]", "  Running --> Paused : Pause [otherwise]")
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
    val switch     = crucible.Graph.Transition("Off", "Switch", List("On"), Nil, conditions)
    val label      =
      "Switch [a#59; b#58; #35;1, f(#95;) #42; 2, #96;owner#96;, Set[Int#93;(1), #34;ann#64;acme.com#34;, #34;#36;#36;#126;a#126;#36;#36;#34;, direction#32;LR]"
    assertEquals(crucible.Graph("Off", List("Off", "On"), List(switch)).mermaid.linesIterator.toList.lift(3), Some(s"  Off --> On : $label"))
  }

  test("a state whose name is a word or an id of Mermaid is declared with an id") {
    // Mermaid draws _Muted_ in italics, and misreads the LR of LRU after a line that ends with "direction".
    for (name <- List("Note", "root", "root_start", "_Muted_", "LRU")) {
      val graph = crucible.Graph(name, List(name, "Noted"), List(crucible.Graph.Transition(name, "Save", List("Noted"), Nil, Nil)))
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
        |  Published --> [*]""".stripMargin
    )
  }

  test("a rejection has every error that it can be in the graph, and no other, as a variable, a value that a pattern binds or a block") {
    object Player extends StateMachine[String, Unit] {
      enum State   {
        case Idle, Done
      }
      enum Error   {
        case NoTrack, NoSound
        case Stuck(at: Int)
      }
      enum Command {
        case Start(track: Int)
        case Stop(failed: Option[Error])
        case Skip(to: Int)
        case Seek(to: Int)
        case Eject
      }
      import Command.*

      private object Jams { def unapply(id: String)(using purelogic.Abort[Error]): Boolean = fail(Error.NoSound) }

      val machine = states(State.Idle) {
        case State.Idle => {
          case Start(track) =>
            var error: Error = Error.NoTrack
            if (track > 2) error = Error.NoSound
            ensure(track == 1, error)
            State.Done
          case Stop(failed) =>
            failed match {
              case Some(error) => fail(error)
              case None        => State.Done
            }
          case Skip(to)     =>
            ensure(
              to == 1,
              if (to > 2) Error.NoTrack
              else {
                val at = to + 1
                Error.Stuck(at)
              }
            )
            State.Done
          case Seek(to)     =>
            val found = if (to > 0) Right(()) else Left(Error.NoTrack)
            found.orFail
            State.Done
          case Eject        =>
            id match {
              case Jams() => State.Idle
              case _      => State.Done
            }
        }
      }
    }
    val all = List("NoTrack", "NoSound", "Stuck")
    assertEquals(Player.machine.graph.transitions.map(_.rejections), List(all, all, List("NoTrack", "Stuck"), all, all))
  }

  test("the graph shows the rejections in the body of an inline rule, and those in the type of any other") {
    assertEquals(
      Door.machine.graph.transitions.map(t => t.command -> t.rejections),
      List(
        "Close" -> List("Locked"),
        "Swing" -> List("Blocked", "TooFast"),
        "Lean"  -> List("TooFast"),
        "Knock" -> List("Locked", "Blocked", "TooFast")
      )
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
