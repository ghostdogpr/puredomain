package crucible.compile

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

  test("the problems of a graph are reported together, at the start of the declaration") {
    val code = machine(
      transitions = """case Idle        => { case Start => Playing(0) }
                      |    case Playing(at)  => {
                      |      case Stop  => Done
                      |      case Pause => if (at > 9) Stuck(at) else Paused(at)
                      |    }
                      |    case Paused(at)   => { case Pause => Paused(at + 1) }""".stripMargin,
      moreStates = "case Stuck(at: Int)\n    case Paused(at: Int)\n    case Lost"
    )
    assertErrors(
      code,
      graphError(
        code,
        "case Paused(at: Int)" -> "Paused never finishes: no final state, one that accepts no command, can be reached from it.",
        "case Lost"            -> "Lost can't be reached from the initial state."
      )
    )
  }

  test("a transition to the state that the outer case binds stays in that state, so it doesn't make the other states reachable") {
    val code = machine(transitions = """case Idle                   => { case Stop => Done }
                                       |    case s @ (Idle | Playing(_)) => { case Pause => s }""".stripMargin)
    assertErrors(code, graphError(code, "case Playing(at: Int)" -> "Playing can't be reached from the initial state."))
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
    // Cases on one line are one place, so their commands are named together, even past four of them.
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
    val later   = machine(transitions = """case Idle        => { case Start => Playing(0) }
                                          |    case Playing(at)  => { case Stop => Done }
                                          |    case Playing(_)   => {
                                          |      case Stop  => Idle
                                          |      case Pause => Playing(1)
                                          |    }""".stripMargin)
    assertErrors(later, neverApplies(later, "case Stop  => Idle", "Stop in Playing is", "case Playing(at)"))
    val sharing = machine(transitions = """val stop: PartialFunction[Command, State] = { case Stop => Done }
                                          |
                                          |    {
                                          |      case Idle        => { case Start => Playing(0) }
                                          |      case Playing(at) => stop orElse { case Stop => Idle; case Pause => Playing(at) }
                                          |    }""".stripMargin)
    assertErrors(sharing, neverApplies(sharing, "case Stop => Idle", "Stop in Playing is", "val stop"))
    assertCompiles(machine(transitions = """val halt: PartialFunction[Command, State] = { case Stop => Idle }
                                           |    val stop: PartialFunction[Command, State] = { case Stop => if (id.isEmpty) fail(Jammed) else Done }
                                           |
                                           |    {
                                           |      case Idle        => stop orElse { case Start => Playing(0) }
                                           |      case Playing(at) => halt orElse stop orElse { case Pause => Playing(at) }
                                           |    }""".stripMargin))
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

  test("a guard that may reject the command, or a value declared before the cases that doesn't share transitions, is reported there") {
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
      machine(transitions =
        "case Idle if purelogic.Abort[String, Boolean] { if (id.isEmpty) fail(\"no id\") else true }.isRight => { case Start => Playing(0) }\n    case Playing(at) => { case Stop => Done }"
      )
    )
    val field   = machine(
      transitions = "case Idle => { case Start => Playing(0) }\n    case Playing(Jams()) => { case Stop => Done }",
      members = "private object Jams { def unapply(at: Int)(using abort: purelogic.Abort[Error]): Boolean = abort.fail(Jammed) }"
    )
    assertErrors(field, Error(lineOf(field, "case Playing(Jams())"), pattern))
    val implied = machine(
      transitions = """given stop: PartialFunction[Command, State] = { case Stop => Done }
                      |
                      |    {
                      |      case Idle            => { case Start => Playing(0) }
                      |      case Playing(Stops()) => stop
                      |    }""".stripMargin,
      members = "private object Stops { def unapply(at: Int)(using stop: PartialFunction[Command, State]): Boolean = stop.isDefinedAt(Stop) }"
    )
    assertErrors(implied, Error(lineOf(implied, "case Playing(Stops())"), pattern))
    val running = machine(transitions = """val stop: PartialFunction[Command, State] = { case Stop => Done }
                                          |
                                          |    {
                                          |      case Idle if stop.isDefinedAt(Stop) => { case Start => Playing(0) }
                                          |      case Playing(at)                    => stop
                                          |    }""".stripMargin)
    assertErrors(running, Error(lineOf(running, "case Idle if"), guardError))
    val called  = machine(transitions = """val stop: PartialFunction[Command, State] = { case Stop => if (id.isEmpty) fail(Jammed) else Done }
                                         |
                                         |    {
                                         |      case Idle        => { case Start => if (stop.isDefinedAt(Stop)) Playing(0) else Done }
                                         |      case Playing(at) => stop
                                         |    }""".stripMargin)
    assertErrors(
      called,
      Error(lineOf(called, "stop.isDefinedAt"), "A val that shares transitions can only be the commands of a state, alone or combined with orElse.")
    )
    val sharing =
      "A value declared before the cases can only share transitions, such as val cancel: PartialFunction[Command, State] = { case Cancel(reason) => Cancelled(reason) }. Compute other values in the transitions."
    val value   = machine(transitions = """val start = List(0).map(at => if (id.isEmpty) fail(Jammed) else at).sum
                                        |
                                        |    {
                                        |      case Idle        => { case Start => Playing(start) }
                                        |      case Playing(at) => { case Stop => Done }
                                        |    }""".stripMargin)
    assertErrors(value, Error(lineOf(value, "val start"), sharing))
    val itself  = machine(transitions = """lazy val stop: PartialFunction[Command, State] = stop
                                         |
                                         |    {
                                         |      case Idle        => { case Start => Playing(0) }
                                         |      case Playing(at) => stop
                                         |    }""".stripMargin)
    assertErrors(
      itself,
      Error(lineOf(itself, "lazy val stop"), sharing),
      Error(
        lineOf(itself, "case Playing(at) => stop"),
        "The commands of a state are cases, possibly combined with orElse with a val declared first in the block given to states: { case Pay(amount) => ... }"
      )
    )
    assertCompiles(
      machine(
        transitions = "case Idle if isReady().orFail => { case Start => Playing(0) }\n    case Playing(at) => { case Stop => Done }",
        members = "private def isReady(): Either[Nothing, Boolean] = Right(true)"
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
                        |    case _: special.type     => { case Stop => Done }
                        |    case Playing(_)          => { case Stop => Idle }""".stripMargin,
        members = "private val special: Playing = Playing(1)"
      )
    )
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
                    |  inline def stop: PartialFunction[Command, State] = { case Stop => Done }""".stripMargin
    val message =
      "The commands of a state can't come from an inline method called with arguments. Share them with an outer case that names the states, such as case Draft(_) | Placed(_, _), or call a helper from a case in each state."
    val path    = machine(
      transitions = "case Idle => { case Start => Playing(0) }\n    case Playing(at) => stops(at) orElse { case Pause => Idle }",
      members = members
    )
    assertErrors(path, Error(lineOf(path, "stops(at) orElse"), message))
    val bound   = machine(transitions = "case Idle => { case Start => Playing(0) }\n    case Playing(at) => stops(at + 1)", members = members)
    assertErrors(bound, Error(lineOf(bound, "stops(at + 1)"), message))
    assertCompiles(
      machine(
        transitions = "case Idle => { case Start => Playing(0) }\n    case Playing(at) => stop orElse { case Pause => Idle }",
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
      "Can't tell which state this is from its type, State: build a case of State here or ascribe it a case or a union of cases. To stay in the state, bind it in the outer case, as in case s @ Placed(_), and return s."
    assertErrors(code, Error(lineOf(code, "restart() }"), message))
    val stay    = machine(transitions = "case Idle => { case Start => Playing(0) }\n    case Playing(at) => { case Stop => Done; case Pause => state }")
    assertErrors(stay, Error(lineOf(stay, "case Pause => state"), message))
    val lost    = machine(
      transitions = "case Idle => { case Start => restart() }\n    case Playing(at) => { case Stop => finish }",
      moreStates = "case Lost",
      members = "private def restart(): Playing | Done.type = Playing(0)\n  private def finish: Done.type = Done"
    )
    assertErrors(lost, graphError(lost, "case Lost" -> "Lost can't be reached from the initial state."))
  }

  test("a transition can't write the state") {
    assertFails(
      machine(transitions = "case Idle => { case Start => set(Done); Playing(0) }\n    case Playing(at) => { case Stop => Done }"),
      "Not found: set"
    )
  }

  test("a state can't keep emit, schedule, fail or a read of the state or the id for later, in a transition or a shared one") {
    def holdingMachine(transition: String, shared: Boolean = false): String            = {
      val idle =
        if (shared) s"val hold: PartialFunction[Command, State] = { $transition }\n\n    {\n    case Idle => hold"
        else s"case Idle => { $transition }"
      machine(
        transitions =
          s"$idle\n    case Held(_) => { case Stop => Playing(0) }\n    case Playing(_) => { case Stop => Done }${if (shared) "\n    }" else ""}",
        moreStates = "case Held(run: () => Unit)",
        members = "enum Event { case Started }"
      )
    }
    def assertRefused(call: String, capability: String, shared: Boolean = false): Unit = {
      val code = holdingMachine(s"case Start => Held(() => $call)", shared)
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
    assertRefused("emit(Event.Started)", "events", shared = true)
    val used                                                                           = "case Start => emit(Event.Started); schedule(1.minute)(Stop); ensure(id.isEmpty, Jammed); Held(() => ())"
    assertCompiles(holdingMachine(used))
    assertCompiles(holdingMachine(used, shared = true))
    assertCompiles(holdingMachine(used).replace(s"{ $used }", s"({ $used }: PartialFunction[Command, State]) orElse { case Stop => Done }"))
    val chained                                                                        = holdingMachine(used, shared = true)
      .replace(
        "\n\n    {",
        "\n    val again: hold.type = hold\n    val both: PartialFunction[Command, State] = again orElse { case Stop => emit(Event.Started); Done }\n\n    {"
      )
      .replace("case Idle => hold", "case Idle => both")
    assertCompiles(chained)
  }

  test("a partial function and a type test that a transition uses itself are compiled as written") {
    def startingMachine(body: String): String = machine(
      transitions = s"case Idle => {\n      case Start =>\n        $body\n        Playing(0)\n    }\n    case Playing(_) => { case Stop => Done }",
      members = "enum Event { case Started }"
    )
    val stopping                              = "{ case Stop => emit(Event.Started); Done }"
    List(s"val own: PartialFunction[Command, State] = $stopping", s"val own = ($stopping: PartialFunction[Command, State])").foreach { own =>
      val code = startingMachine(own)
      assertEquals(Snippets.compile(code).map(_.line).distinct, List(lineOf(code, "val own")))
    }
    assertFails(startingMachine("id match { case _: Null => (); case _ => () }"), "class Null cannot be used in runtime type tests")
  }

  test("a state machine can be declared in a method or in a class, be a class, and take its states from a trait") {
    val code    = machine(
      transitions = "case Idle => { case Start => emit(Event.Started); Playing(0) }\n    case Playing(at) => { case Stop => Done }",
      members = "enum Event { case Started }"
    ).replace("\nval Players = Model[Unit](Player)\n", "")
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
    assertCompiles(code + exactly("Player(\"a\", Player.Command.Pause)", "crucible.Request[Player.type, Player.NotAllowed | Player.Error, Unit]"))
    assertFails(
      code + "\nobject Requests {\n  val pause: crucible.Request[Player.type, Nothing, Nothing] = Player(\"a\", Player.Command.Pause)\n}\n",
      "Required: crucible.Request[snippet.Player.type, Nothing, Nothing]"
    )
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
    val boxed = """case Idle        => { case Start => Playing(0) }
                  |    case Playing(at)  => {
                  |      case Stop  => Done
                  |      case Pause => box(at)
                  |    }
                  |    case Boxed(_)     => { case Stop => Done }""".stripMargin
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

  // The ticket from the StateMachine Scaladoc.
  private def ticket(open: String): String =
    s"""package snippet
       |
       |import crucible.*
       |
       |final case class Agent(name: String)
       |
       |object Ticket extends StateMachine[Int, Agent] {
       |  enum State {
       |    case Open
       |    case Assigned(name: String)
       |    case Closed
       |  }
       |
       |  enum Error {
       |    case MissingName
       |  }
       |
       |  enum Command {
       |    case Assign(name: String)
       |    case Close
       |  }
       |
       |  import Command.*, Error.*, State.*
       |
       |  val machine = states(Open) {
       |    $open
       |    case Open | Assigned(_) => { case Close => Closed }
       |  }
       |}
       |
       |val Helpdesk = Model[Agent](Ticket)
       |""".stripMargin

  test("the fall-through and the rejection of the StateMachine Scaladoc compile, and a case after the rejection never applies") {
    val fallback = "case Open => { case Assign(_) => Assigned(context.name) }"
    assertCompiles(ticket(s"case Open => { case Assign(name) if name.nonEmpty => Assigned(name) }\n    $fallback"))
    val rejects  = """case Open => {
                     |      case Assign(name) =>
                     |        ensure(name.nonEmpty, MissingName)
                     |        Assigned(name)
                     |    }""".stripMargin
    assertCompiles(ticket(rejects))
    val dead     = ticket(s"$rejects\n    $fallback")
    assertErrors(dead, neverApplies(dead, fallback, "Assign in Open is", "case Assign(name) =>"))
  }
}
