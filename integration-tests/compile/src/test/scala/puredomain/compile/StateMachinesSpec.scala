package puredomain.compile

import Snippets.{exactly, lineOf, machine, Error}

class StateMachinesSpec extends CompileSuite {

  private def graphError(code: String, problems: (String, String)*): Error =
    Error(
      lineOf(code, "states(Idle)"),
      problems
        .map((state, message) => s"  - $message (Snippet.scala:${lineOf(code, state)})")
        .mkString("The graph of Player has problems:\n", "\n", "")
    )

  private def at(code: String, text: String): String = s"Snippet.scala:${lineOf(code, text)}"

  private def neverApplies(code: String, dead: String, handled: String, earlier: String): Error =
    Error(lineOf(code, dead), s"This case never applies: $handled already handled at ${at(code, earlier)}.")

  private val playerWithoutError = machine().replace("enum Error {\n    case Jammed\n  }", "").replace("Error.*, ", "")

  test("the problems of a graph are reported together, at the start of the declaration") {
    val code = machine(
      transitions = """case Idle        => { case Start => Playing(0) }
                      |    case Playing(_)  => { case Stop => Done }
                      |    case Lost        => { case Start => Stuck(0) }""".stripMargin,
      moreStates = "case Stuck(at: Int)\n    case Lost"
    )
    assertErrors(
      code,
      graphError(
        code,
        "case Stuck(at: Int)" -> "Stuck can't be reached from the initial state.",
        "case Lost"           -> "Lost can't be reached from the initial state."
      )
    )
  }

  test("a transition to the state that the outer case binds, or to state, stays in that state, so it doesn't make the other states reachable") {
    val bound = machine(transitions = """case Idle                   => { case Stop => Done }
                                        |    case s @ (Idle | Playing(_)) => { case Pause => s }""".stripMargin)
    assertErrors(bound, graphError(bound, "case Playing(at: Int)" -> "Playing can't be reached from the initial state."))
    val state = machine(transitions = """case Idle               => { case Stop => Done }
                                        |    case Idle | Playing(_) => { case Pause => state }""".stripMargin)
    assertErrors(state, graphError(state, "case Playing(at: Int)" -> "Playing can't be reached from the initial state."))
    val owned = s"${state.replace("object Player", "object Owner { class Player").replace("val Players = Model(Player)", "}")}"
    assertErrors(owned, graphError(owned, "case Playing(at: Int)" -> "Playing can't be reached from the initial state."))
  }

  test("a state that no case names is final, so a wildcard skips it, and a case that only matches final states never applies") {
    val finals = machine(transitions = "case _ => { case Start => Playing(0) }")
    assertErrors(
      finals,
      graphError(
        finals,
        "case Playing(at: Int)" -> "Playing can't be reached from the initial state.",
        "case Done"             -> "Done can't be reached from the initial state."
      ),
      Error(lineOf(finals, "case _ =>"), "This case never applies: it only matches states that no case names, which are final.")
    )
  }

  test("a case whose commands the earlier cases matching its states already accept never applies, which is reported at that case") {
    val one   = machine(transitions = """case Idle             => { case Start => Playing(0) }
                                       |    case Playing(at: Int)  => { case Stop => Done }
                                       |    case Playing(_)        => { case Stop => Idle }""".stripMargin)
    assertErrors(one, neverApplies(one, "case Playing(_)", "Stop in Playing is", "case Playing(at: Int)  =>"))
    val fails = machine(transitions = """case Idle       => { case Start => ensure(id.nonEmpty, Jammed); Playing(0) }
                                        |    case Playing(_) => { case Stop => Done }
                                        |    case Idle       => { case Start => Done }""".stripMargin)
    assertErrors(fails, neverApplies(fails, "case Start => Done", "Start in Idle is", "case Start => ensure"))
    val tuple = machine(
      transitions = """case Idle             => { case Start => Playing(0) }
                      |    case Playing(at = _)   => { case Stop => Done; case Seek((a, b)) => Playing(a + b) }
                      |    case Playing(_)        => { case Seek(_) => Idle }""".stripMargin,
      commands = "case Start\n    case Stop\n    case Seek(to: (Int, Int))"
    )
    assertErrors(tuple, neverApplies(tuple, "case Seek(_)", "Seek in Playing is", "case Seek((a, b))"))
    val both  = machine(transitions = """case Idle               => {
                                       |      case Start => Playing(0)
                                       |      case Stop  => Done
                                       |    }
                                       |    case Playing(at)         => { case Stop => Done }
                                       |    case Idle | Playing(_)   => { case Stop => Idle }""".stripMargin)
    assertErrors(
      both,
      Error(
        lineOf(both, "case Idle | Playing(_)"),
        s"This case never applies: Stop in Idle is already handled at ${at(both, "case Stop  => Done")}; Stop in Playing is already handled at ${at(both, "case Playing(at)")}."
      )
    )
    val mixed = machine(transitions = """case Idle               => { case Start => Playing(0) }
                                        |    case Idle | Playing(0)   => { case Stop => Done }
                                        |    case Idle                => { case Stop => Idle }""".stripMargin)
    assertErrors(mixed, neverApplies(mixed, "case Idle                =>", "Stop in Idle is", "case Idle | Playing(0)"))
    // Cases on one line are in one place, so their commands are named together.
    val line  = machine(
      transitions = """case Idle        => { case Start => Playing(0); case Pause | Stop | Seek | Eject | Load => Done }
                      |    case Playing(at)  => { case Stop => Done }
                      |    case Idle         => { case Start | Pause | Stop | Seek | Eject | Load => Idle }""".stripMargin,
      commands = List("Start", "Pause", "Stop", "Seek", "Eject", "Load").map(c => s"case $c").mkString("\n    ")
    )
    assertErrors(
      line,
      neverApplies(
        line,
        "case Start | Pause | Stop | Seek | Eject | Load => Idle",
        "Start, Pause, Stop, Seek, Eject and Load in Idle are",
        "case Idle        =>"
      )
    )
  }

  test("a command case that earlier cases already accept in every state that uses it never applies, which is reported at that case") {
    val later = machine(transitions = """case Idle        => { case Start => Playing(0) }
                                          |    case Playing(at)  => { case Stop => Done }
                                          |    case Playing(_)   => {
                                          |      case Stop  => Idle
                                          |      case Pause => Playing(1)
                                          |    }""".stripMargin)
    assertErrors(later, neverApplies(later, "case Stop  => Idle", "Stop in Playing is", "case Playing(at)"))
  }

  test("an extractor of the user's on one state names that state, and matches none of its values for sure") {
    List("Big(0)", "Big(at)").foreach { pattern =>
      assertCompiles(
        machine(
          transitions =
            s"case Idle => { case Start => Playing(0) }\n    case $pattern => { case Stop => Done }\n    case Playing(_) => { case Stop => Idle }",
          members = "private object Big { def unapply(playing: Playing): Option[Int] = Option.when(playing.at > 9)(playing.at) }"
        )
      )
    }
  }

  test("a pattern that names no case, such as a value of the whole type or an extractor on it, is reported at that pattern") {
    assertCompiles(
      machine(
        transitions = "case `idle` => { case Start => Playing(0) }\n    case Playing(at) => { case Stop => Done }",
        members = "private val idle: Idle.type = Idle"
      )
    )
    val message   = "Can't tell which cases this pattern matches: match a case by its constructor, its name or its type."
    val value     = machine(
      transitions =
        "case Idle => { case Start => Playing(0) }\n    case `stopped` => { case Stop => Done }\n    case Playing(at) => { case Stop => Done }",
      members = "private val stopped: State = Playing(-1)"
    )
    assertErrors(value, Error(lineOf(value, "case `stopped`"), message))
    val extractor = machine(
      transitions = "case Idle => { case Go() => Playing(0) }\n    case Playing(at) => { case Stop => Done }",
      members = "private object Go { def unapply(c: Command): Boolean = c == Start }"
    )
    assertErrors(extractor, Error(lineOf(extractor, "case Go()"), message))
  }

  test("a guard or a pattern that may reject the command is reported there") {
    val pattern = guardError.replace("A guard", "A pattern")
    val code    = machine(
      transitions = "case Idle if isJammed() => { case Start => Playing(0) }\n    case Playing(at) => { case Stop => Done }",
      members = "private type Jam = purelogic.Abort[Error]\n  private def isJammed()(using Jam): Boolean = fail(Jammed)"
    )
    assertErrors(code, Error(lineOf(code, "case Idle if"), guardError))
    val byName  = machine(
      transitions = "case Idle if isJammed => { case Start => Playing(0) }\n    case Playing(at) => { case Stop => Done }",
      members = "private def isJammed(using abort: => purelogic.Abort[Error]): Boolean = abort.fail(Jammed)"
    )
    assertErrors(byName, Error(lineOf(byName, "case Idle if"), guardError))
    val generic = machine(
      transitions = "case Idle if isBad => { case Start => Playing(0) }\n    case Playing(at) => { case Stop => Done }",
      members = "private def isBad(using abort: purelogic.Abort[Bad[String]]): Boolean = abort.fail(Bad(\"jammed\"))"
    ).replace("enum Error {\n    case Jammed\n  }", "final case class Bad[A](a: A)\n  type Error = Bad[Int] | Bad[String]")
      .replace("import Command.*, Error.*, State.*", "import Command.*, State.*")
    assertErrors(generic, Error(lineOf(generic, "case Idle if"), guardError))
    val group   = generic
      .replace(
        "final case class Bad[A](a: A)\n  type Error = Bad[Int] | Bad[String]",
        "sealed trait Err[A]\n  final case class Bad[A](a: A) extends Err[A]\n  type Error = Err[String]"
      )
      .replace("purelogic.Abort[Bad[String]]", "purelogic.Abort[Err[String]]")
    assertErrors(group, Error(lineOf(group, "case Idle if"), guardError))
    assertCompiles(
      machine(
        transitions =
          "case Idle if purelogic.Abort[Error, Boolean] { if (id.isEmpty) fail(Jammed); mustStart; true }.isRight => { case Start => Playing(0) }\n    case Playing(at) => { case Stop => Done }",
        members = "private def mustStart: Rule[Error] = ensure(id.nonEmpty, Jammed)"
      )
    )
    val inlined = machine(
      transitions = "case Idle if { mustStart; true } => { case Start => Playing(0) }\n    case Playing(at) => { case Stop => Done }",
      members = "private inline def mustStart: Rule[Error] = ensure(id.nonEmpty, Jammed)"
    )
    assertErrors(inlined, Error(lineOf(inlined, "case Idle if"), guardError))
    val field   = machine(
      transitions = "case Idle => { case Start => Playing(0) }\n    case Playing(Jams()) => { case Stop => Done }",
      members = "private object Jams { def unapply(at: Int)(using abort: purelogic.Abort[Error]): Boolean = abort.fail(Jammed) }"
    )
    assertErrors(field, Error(lineOf(field, "case Playing(Jams())"), pattern))
    val second  = field.replace("(using abort", "(using purelogic.StateReader[State])(using abort")
    assertErrors(second, Error(lineOf(second, "case Playing(Jams())"), pattern))
    val inside  = field.replace("case Playing(Jams()) =>", "case Playing(at) if (at match { case Jams() => true; case _ => false }) =>")
    assertErrors(inside, Error(lineOf(inside, "case Playing(at) if"), guardError))
    assertCompiles(
      machine(
        transitions = "case Idle => { case Start => Playing(0) }\n    case playing @ Playing(at @ Latest()) => { case Stop => Done }",
        members = "private object Latest { def unapply(at: Int)(using purelogic.StateReader[State]): Boolean = state == Playing(at) }"
      )
    )
    assertCompiles(
      machine(
        transitions = "case Idle if isNamed => { case Start => Playing(0) }\n    case Playing(at) => { case Stop => Done }",
        members = "private def isNamed: Read[Nothing, Boolean] = id.nonEmpty"
      )
    )
  }

  test("a case applies when the earlier cases don't accept its commands in one of its states, or only for some values") {
    assertCompiles(machine(transitions = """case Idle               => { case Start => Playing(0) }
                                           |    case Playing(at)         => { case Stop => Done }
                                           |    case Idle | Playing(_)   => { case Stop => Done }""".stripMargin))
    assertCompiles(machine(transitions = """case Idle         => { case Start => Playing(0) }
                                           |    case Playing(0)   => { case Stop => Done }
                                           |    case Playing(at)  => {
                                           |      case Pause if at > 1 => Idle
                                           |      case Stop            => Done
                                           |    }
                                           |    case Playing(_)   => { case Pause => Playing(0) }""".stripMargin))
    assertCompiles(
      machine(
        transitions = """case Idle               => { case Start => Playing(0) }
                        |    case Playing(at)         => { case Stop => Done; case Seek(_) => Playing(at) }
                        |    case Playing(_)          => { case Seek(_*) => Idle }""".stripMargin,
        commands = "case Start\n    case Stop\n    case Seek(to: Int*)"
      )
    )
    assertCompiles(
      machine(
        transitions = """case Idle               => { case Start => Playing(0) }
                        |    case Playing(at)         => { case Load(_: Array[Byte]) => Done; case Load(_) => Idle }""".stripMargin,
        commands = "case Start\n    case Load(data: Array[?])"
      )
    )
    assertCompiles(
      machine(
        transitions = """case Idle               => { case Start => Playing(0) }
                        |    case _: special.type     => { case Stop => Done }
                        |    case Playing(_)          => { case Stop => Idle }""".stripMargin,
        members = "private val special: Playing = Playing(1)"
      )
    )
  }

  test("a machine whose graph has many transitions compiles") {
    val more = (1 to 30).map(i => s"S$i")
    val next = more.zipWithIndex.map((state, i) => s"case C$i => $state").mkString("; ")
    assertCompiles(
      machine(
        transitions = s"""case Idle => { case Start => Playing(0); $next }
                         |    case Playing(_) => { case Stop => Done }
                         |    case ${more.mkString(" | ")} => { case Stop => Done; case _ => state }""".stripMargin,
        moreStates = more.map("case " + _).mkString("\n    "),
        commands = (List("case Start", "case Stop") ++ (0 until 40).map(i => s"case C$i")).mkString("\n    ")
      )
    )
  }

  test("transitions that aren't a case for each state, such as a value declared before the cases, are reported there") {
    val shape =
      "Write the transitions as a case for each state, whose body is a case for each command: { case Draft(items) => { case Place => Placed(items) } }"
    val code  = machine(transitions = """val stop: PartialFunction[Command, State] = { case Stop => Done }
                                       |
                                       |    {
                                       |      case Idle        => { case Start => Playing(0) }
                                       |      case Playing(at) => stop
                                       |    }""".stripMargin)
    assertErrors(
      code,
      Error(
        lineOf(code, "states(Idle)"),
        shape
      )
    )
    val cases =
      "{\n      case Idle => { case Start => Playing(0) }\n      case Playing(_) => { case Stop => Stopped(now.toString); case Pause => now }\n    }"
    val other = machine(transitions = s"now => (if (now == Done) Idle else now) match $cases", moreStates = "case Stopped(from: String)")
    assertErrors(other, Error(lineOf(other, "now =>"), shape))
    assertCompiles(machine(transitions = s"now => now match $cases", moreStates = "case Stopped(from: String)").replace("    case Done\n", ""))
  }

  test("the commands of a state written as a match on another value are reported at that match") {
    val code =
      machine(transitions = "case Idle => id match { case _ => { case Start => Playing(0) } }\n    case Playing(at) => { case Stop => Done }")
    assertErrors(
      code,
      Error(
        lineOf(code, "case Idle =>"),
        "Write the commands of a state as a case block, such as { case Pay(amount) => ... }. A match on another value can't choose them, but a transition can match on it."
      )
    )
  }

  test("the commands of a state that come from an inline method called with arguments are reported at the call") {
    val members = """inline def stops(at: Int): PartialFunction[Command, State] = { case Stop => if (at > 0) Done else Idle }
                    |  inline def stop: PartialFunction[Command, State] = { case Stop => Done }
                    |  inline def pause(): PartialFunction[Command, State] = { case Pause => Idle }""".stripMargin
    val message =
      "The commands of a state can't come from an inline method called with arguments. Share them with an outer case that names the states, such as case Draft(_) | Placed(_, _), or call a helper from a case in each state."
    val path    = machine(
      transitions = "case Idle => { case Start => Playing(0) }\n    case Playing(at) => stops(at)",
      members = members
    )
    assertErrors(path, Error(lineOf(path, "stops(at)"), message))
    val bound   = machine(transitions = "case Idle => { case Start => Playing(0) }\n    case Playing(at) => stops(at + 1)", members = members)
    assertErrors(bound, Error(lineOf(bound, "stops(at + 1)"), message))
    assertCompiles(
      machine(
        transitions = "case Idle => { case Start => Playing(0) }\n    case Playing(at) => stop\n    case Playing(_) => pause()",
        members = members
      )
    )
  }

  test("a transition whose target state can't be told from its type is reported at that expression, unless it is ascribed cases") {
    // restart is inline, so the error is reported at its call rather than inside it.
    val code    = machine(
      transitions = "case Idle => { case Start => restart() }\n    case Playing(at) => { case Stop => Done }",
      members = "private def start(): State = Playing(0)\n  private inline def restart(): State = start()"
    )
    val message =
      "Can't tell which state this is from its type, State: build a case of State here or ascribe it a case or a union of cases. To stay in the state, return state."
    assertErrors(code, Error(lineOf(code, "restart() }"), message))
    val lost    = machine(
      transitions = "case Idle => { case Start => restart() }\n    case Playing(at) => { case Stop => finish }",
      moreStates = "case Lost",
      members = "private def restart(): Playing | Done.type = Playing(0)\n  private def finish: Done.type = Done"
    )
    assertCompiles(
      machine(
        transitions = "case Idle => { case Start => restart(0) }\n    case Playing(at) => { case Stop => Done }",
        members = "private inline def playing(at: Int): State = Playing(at)\n  private inline def restart(at: Int): State = playing(at + 1)"
      )
    )
    assertCompiles(
      machine(
        transitions = "case Idle => { case Start => next(0) }\n    case Playing(at) => { case Pause => next(at) }",
        members = "private inline def next(at: Int): State = if (at > 9) Done else Playing(at + 1)"
      )
    )
    assertErrors(lost, graphError(lost, "case Lost" -> "Lost can't be reached from the initial state."))
    assertCompiles(
      machine(transitions = """case Idle => { case Start => Playing(0) }
                              |    case p: Playing => {
                              |      case Pause => p.copy(at = 1)
                              |      case Stop  =>
                              |        val next: Done.type = Done
                              |        next
                              |    }""".stripMargin)
    )
    assertCompiles(
      machine(transitions = """case Idle        => { case Start => try Playing(id.toInt) catch { case _: NumberFormatException => Done } }
                              |    case Playing(at) => { case Stop => Done }""".stripMargin)
    )
  }

  test("transitions share a helper that emits, schedules and rejects, and the graph has the cases that its type names") {
    def sharing(next: String, body: String = "ensure(id.nonEmpty, Jammed); emit(Event.Stopped); schedule(1.minute)(Start); Done") = machine(
      transitions = "case Idle => { case Start => Playing(0); case Stop => stop }\n    case Playing(_) => { case Stop => stop }",
      members = s"enum Event { case Stopped }\n  private def stop: Decide[Error, $next] = { $body }"
    )
    assertCompiles(sharing("Done.type"))
    val unnamed                                                                                                                   = sharing("State")
    assertFails(unnamed, "Can't tell which state this is from its type, State")
    val idle                                                                                                                      = sharing("Idle.type", "Idle")
    assertErrors(idle, graphError(idle, "case Done" -> "Done can't be reached from the initial state."))
    assertFails(
      sharing("Done.type", "purelogic.State.set[State](Idle); Done"),
      "This code needs a StateWriter[snippet.Player.State]."
    )
    val guard                                                                                                                     = sharing("Done.type").replace("case Idle =>", "case Idle if stop == Done =>")
    assertErrors(guard, Error(lineOf(guard, "case Idle if"), guardError))
  }

  test("a transition can't write the state") {
    assertFails(
      machine(transitions = "case Idle => { case Start => set(Done); Playing(0) }\n    case Playing(at) => { case Stop => Done }"),
      "Not found: set"
    )
  }

  test("a state can't keep emit, schedule, fail or a read of the state or the id for later in a transition") {
    def holdingMachine(transition: String): String            = machine(
      transitions = s"case Idle => { $transition }\n    case Held(_) => { case Stop => Playing(0) }\n    case Playing(_) => { case Stop => Done }",
      moreStates = "case Held(run: () => Unit)",
      members = "enum Event { case Started }"
    )
    def assertRefused(call: String, capability: String): Unit = {
      val code = holdingMachine(s"case Start => Held(() => $call)")
      assertErrors(
        code,
        Error(
          lineOf(code, "case Start => Held"),
          s"Found:    snippet.Player.State^{$capability}\nRequired: snippet.Player.State\n\nNote that capability `$capability` cannot flow into capture set {}."
        )
      )
    }
    assertRefused("emit(Event.Started)", "events")
    assertRefused("schedule(1.minute)(Stop)", "deadlines")
    assertRefused("fail(Jammed)", "abort")
    assertRefused("{ val now = state }", "reader")
    assertRefused("{ val now = id }", "call")
    val used                                                  = "case Start => emit(Event.Started); schedule(1.minute)(Stop); ensure(id.isEmpty, Jammed); Held(() => ())"
    assertCompiles(holdingMachine(used))
    assertCompiles(holdingMachine(used).replace(s"{ $used }", s"({ $used }: PartialFunction[Command, State])"))
  }

  test("a partial function and a type test that a transition uses itself are compiled as written") {
    def startingMachine(body: String): String = machine(
      transitions = s"case Idle => {\n      case Start =>\n        $body\n        Playing(0)\n    }\n    case Playing(_) => { case Stop => Done }",
      members = "enum Event { case Started }"
    )
    val stopping                              = "{ case Stop => emit(Event.Started); Done }"
    List(s"val own: PartialFunction[Command, State] = $stopping", s"val own = ($stopping: PartialFunction[Command, State])").foreach { own =>
      val code   = startingMachine(own)
      val errors = Snippets.compile(code)
      assertEquals(errors.map(_.line).distinct, List(lineOf(code, "val own")))
      assert(errors.forall(_.message.contains("Note that capability `events` cannot flow into capture set {}.")), errors)
    }
    assertFails(startingMachine("id match { case _: Null => (); case _ => () }"), "class Null cannot be used in runtime type tests")
  }

  test("a state machine can be declared in a method or in a class, be a class, and take its states from a trait") {
    val code    = machine(
      transitions = "case Idle => { case Start => emit(Event.Started); Playing(0) }\n    case Playing(at) => { case Stop => Done }",
      members = "enum Event { case Started }"
    ).replace("\nval Players = Model(Player)\n", "")
    val start   = code.indexOf("object Player")
    val imports = code.take(start)
    val player  = code.drop(start)
    assertCompiles(s"${imports}def graph(): String = {\n$player\n  Player.mermaid\n}\n")
    assertCompiles(s"${imports}class Owner {\n$player\n}\n")
    assertCompiles(imports + player.replace("object Player", "class Player"))
    val states  = "enum State {\n    case Idle\n    case Playing(at: Int)\n    case Done\n    \n  }"
    assert(player.contains(states))
    val shared  = player.replace(states, "").replace("StateMachine[String, Unit]", "StateMachine[String, Unit] with Playback")
    assertCompiles(s"${imports}def graph(): String = {\n  trait Playback { $states }\n$shared\n  Player.mermaid\n}\n")
  }

  test("a state machine's request is rejected with NotAllowed or an Error and replies nothing") {
    val code = machine()
    assertCompiles(
      code + exactly("Player(\"a\", Player.Command.Pause)", "puredomain.Request[Player.type, Player.NotAllowed | Player.Error, Unit]")
    )
  }

  test("a transition can't reject with an error that the state machine doesn't declare") {
    val code = machine(
      transitions = "case Idle => { case Start => fail(Broken()); Playing(0) }\n    case Playing(at) => { case Stop => Done }",
      members = "case class Broken()"
    )
    assertErrors(code, Error(lineOf(code, "fail(Broken())"), unlisted("Player.Broken", "the Error of this state machine")))
  }

  test("a state machine that declares no Error is only rejected with NotAllowed") {
    assertCompiles(
      playerWithoutError + exactly("Player(\"a\", Player.Command.Pause)", "puredomain.Request[Player.type, Player.NotAllowed, Unit]")
    )
  }

  test("a state machine whose Error is an opaque type can be rejected with it") {
    val code   = machine().replace("enum Error {\n    case Jammed\n  }", "type Error = Reasons.Reason").replace("Error.*, ", "")
    val opaque = "\nobject Reasons { opaque type Reason = String }\n"
    assertCompiles(
      code + opaque + exactly(
        "Player(\"a\", Player.Command.Pause)",
        "puredomain.Request[Player.type, Player.NotAllowed | Reasons.Reason, Unit]"
      )
    )
  }

  test("a state machine that a trait declares can still be rejected with the Error that it leaves abstract, since an object can declare it") {
    val code                      = playerWithoutError.replace("object Player", "trait Player").replace("val Players = Model(Player)", "")
    def pause(rejections: String) =
      s"\nobject Pause { def pause(player: Player): puredomain.Request[player.type, $rejections, Unit] = player(\"a\", player.Command.Pause) }\n"
    assertCompiles(code + pause("player.NotAllowed | player.Error"))
    assertFails(code + pause("player.NotAllowed"), "player.Error")
  }

  test("a command family that a local or anonymous class extends is reported at the family") {
    val anonymous = machine(members = "val plain: Command = new Command {}").replace(
      "enum Command {\n    case Start\n    case Pause\n    case Stop\n  }",
      "sealed trait Command\n  object Command {\n    case object Start extends Command\n    case object Pause extends Command\n    case object Stop extends Command\n  }"
    )
    assertErrors(
      anonymous,
      Error(
        lineOf(anonymous, "sealed trait Command"),
        "A local or anonymous class extends Command, so its commands aren't all known: declare each as a case."
      )
    )
  }

  test("a case named like another, or a sealed class that isn't abstract, is reported there, and a generic case is one state") {
    val code  = machine().replace(
      "enum State {\n    case Idle\n    case Playing(at: Int)\n    case Done\n    \n  }",
      """sealed trait State
        |  object State {
        |    case object Idle extends State
        |    final case class Playing(at: Int) extends State
        |    case object Done extends State
        |    sealed trait Stopped extends State
        |    object Stopped { case object Done extends Stopped }
        |  }""".stripMargin
    )
    assertErrors(
      code,
      Error(lineOf(code, "object Stopped"), "Another of the states is named Done: give it another name, since the graph names them.")
    )
    val group = code
      .replace("sealed trait Stopped extends State", "sealed class Stopped extends State")
      .replace("case object Done extends Stopped", "case object Over extends Stopped")
    assertErrors(group, Error(lineOf(group, "sealed class Stopped"), "Stopped must be abstract or final, so that each of the states is one case."))
    val wider = code
      .replace("case object Done extends Stopped", "case object Over extends Stopped")
      .replace("case object Done extends State", "class Done extends State\n    case object Ended extends Done, State")
      .replace("case Stop => Done", "case Stop => Ended")
    assertErrors(
      wider,
      Error(
        lineOf(wider, "case object Ended"),
        "Ended extends Done, another of the states, so that a value of it would be both: each of the states must be one case."
      )
    )
    assertCompiles(
      machine().replace(
        "enum Error {\n    case Jammed\n  }",
        "sealed trait Error\n  object Error {\n    case object Jammed extends Error\n    sealed class Worn extends Error\n    final class Torn extends Worn\n  }"
      )
    )
    val open  = code.replace("sealed trait Stopped extends State", "trait Stopped extends State")
    assertErrors(open, Error(lineOf(open, "trait Stopped"), "Stopped must be sealed, so that each of the states is one case."))
    val root  = machine().replace(
      "enum Command {\n    case Start\n    case Pause\n    case Stop\n  }",
      "sealed class Command\n  object Command {\n    case object Start extends Command\n    case object Pause extends Command\n    case object Stop extends Command\n  }"
    )
    assertErrors(
      root,
      Error(
        lineOf(root, "sealed class Command"),
        "Command must be an enum, a sealed trait or a sealed abstract class, so that its commands are known."
      )
    )
    val union = machine().replace("enum State {", "type State = Case.Idle.type | Case.Playing | Case.Done.type\n  val State = Case\n  enum Case {")
    assertFails(union, "Idle | Playing | Done must be an enum, a sealed trait or a sealed abstract class, so that its states are known.")
    val boxed = """case Idle        => { case Start => Playing(0) }
                  |    case Playing(at)  => {
                  |      case Stop  => Done
                  |      case Pause => box(at)
                  |    }
                  |    case Boxed(_)     => { case Stop => Done }""".stripMargin
    val phase = machine().replace(
      "enum State {\n    case Idle\n    case Playing(at: Int)\n    case Done\n    \n  }",
      """enum Phase[A] {
        |    case Idle extends Phase[String]
        |    case Playing(at: Int) extends Phase[String]
        |    case Done extends Phase[String]
        |    case Count extends Phase[Int]
        |    case Counted(count: Int) extends Phase[Int]
        |    case Boxed[B](value: B) extends Phase[Int]
        |  }
        |  val State = Phase
        |  type State = Phase[String]""".stripMargin
    )
    assertCompiles(phase)
    assertCompiles(
      phase
        .replace("enum Phase[A]", "enum Phase[+A]")
        .replace("    case Boxed[B](value: B) extends Phase[Int]\n", "")
        .replace("Phase[Int]", "Phase[Any]")
    )
    assertCompiles(
      machine(transitions = boxed, moreStates = "case Boxed[A](value: A)", members = "private def box(at: Int): Boxed[Int] | Done.type = Boxed(at)")
    )
    assertCompiles(
      machine(transitions = boxed, members = "private def box(at: Int): Held[Int] | Done.type = Boxed(at)").replace(
        "enum State {\n    case Idle\n    case Playing(at: Int)\n    case Done\n    \n  }",
        """sealed trait State
          |  object State {
          |    case object Idle extends State
          |    final case class Playing(at: Int) extends State
          |    case object Done extends State
          |    sealed trait Held[A] extends State
          |    final case class Boxed[A](value: A) extends Held[A]
          |  }""".stripMargin
      )
    )
  }
}
