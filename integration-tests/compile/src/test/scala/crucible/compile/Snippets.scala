package crucible.compile

import java.nio.file.{Files, Path}
import java.util.Comparator

import dotty.tools.dotc.Driver
import dotty.tools.dotc.reporting.StoreReporter
import dotty.tools.dotc.util.SourcePosition

/**
  * Compiles snippets of user code as a user project compiles its main code, in safe mode, against the library.
  */
object Snippets {

  final case class Error(line: Int, message: String)

  private val safeMode = "-language:experimental.safe"

  // Warnings don't fail the compilation, so that each test sees only the errors it is about.
  private val options = List("-color:never")

  def compile(code: String, safe: Boolean = true): List[Error] = {
    val dir = Files.createTempDirectory("crucible-snippet")
    try {
      val source   = dir.resolve("Snippet.scala")
      Files.writeString(source, code)
      val reporter = new StoreReporter()
      val args     = options ++ Option
        .when(safe)(safeMode) ++ List("-classpath", classpath, "-d", Files.createDirectory(dir.resolve("out")).toString, source.toString)
      new Driver().process(args.toArray, reporter)

      // The reporter keeps the latest error first. An error in code inlined from the library is at the user's inline call,
      // as sbt reports it.
      def line(pos: SourcePosition): Int =
        if (!pos.exists) 0 else if (pos.source.file.jpath == source || !pos.outer.exists) pos.line + 1 else line(pos.outer)
      reporter.allErrors.reverse.map(e => Error(line(e.pos), e.message))
    } finally delete(dir)
  }

  private lazy val classpath: String =
    sys.props.get("crucible.snippets.classpath").getOrElse(throw new IllegalStateException("Run the compile harness through sbt."))

  private def delete(dir: Path): Unit = {
    val paths = Files.walk(dir)
    try paths.sorted(Comparator.reverseOrder[Path]()).forEach(Files.delete(_))
    finally paths.close()
  }

  /**
    * A counter aggregate, listed in a model, whose `Add` command runs `decide`. Its parent is `Aggregate` or `EventSourced`.
    */
  def aggregate(
    decide: String = "set(state.add(amount)); state.value",
    members: String = "",
    context: String = "Unit",
    model: String = "Unit",
    parent: String = "Aggregate"
  ): String =
    s"""package snippet
       |
       |import crucible.*
       |
       |sealed trait Person
       |case class Customer(id: String) extends Person
       |
       |object Counter extends $parent[String, $context] {
       |  $members
       |  case class State(value: Int) {
       |    def add(amount: Int): State = State(value + amount)
       |  }
       |  case class Closed()
       |
       |  enum Command[+E, +A] {
       |    case Add(amount: Int) extends Command[Closed, Int]
       |  }
       |
       |  def initial = State(0)
       |
       |  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
       |    case Command.Add(amount) =>
       |      $decide
       |  }
       |}
       |
       |val Counters = Model[$model](Counter)
       |""".stripMargin

  def query(answer: String, error: String = "Closed"): String =
    s"""def value(at: Id): Query[$error, Int] = query(at) {
       |    $answer
       |  }""".stripMargin

  /**
    * A media player state machine, listed in a model.
    */
  def machine(
    transitions: String = "case Idle => { case Start => Playing(0) }\n    case Playing(at) => { case Stop => Done }",
    moreStates: String = "",
    commands: String = "case Start\n    case Pause\n    case Stop",
    members: String = ""
  ): String =
    s"""package snippet
       |
       |import crucible.*
       |
       |object Player extends StateMachine[String, Unit] {
       |  enum State {
       |    case Idle
       |    case Playing(at: Int)
       |    case Done
       |    $moreStates
       |  }
       |
       |  enum Error {
       |    case Jammed
       |  }
       |
       |  enum Command {
       |    $commands
       |  }
       |
       |  import Command.*, Error.*, State.*
       |  $members
       |
       |  val machine = states(Idle) {
       |    $transitions
       |  }
       |}
       |
       |val Players = Model[Unit](Player)
       |""".stripMargin

  /**
    * Code of an application that wires and calls the runtime of `Counters`, with a store that only keeps what it has a `Text`
    * for. Such code isn't in safe mode.
    */
  def application(main: String): String =
    s"""
       |object Application {
       |  import crucible.runtime.*
       |
       |  final class Text[A] extends Store.Format[A, String] {
       |    def encode(value: A): String  = value.toString
       |    def decode(stored: String): A = sys.error(stored)
       |  }
       |  object Text {
       |    given text: [A <: java.io.Serializable | AnyVal] => Text[A] = new Text[A]
       |  }
       |  trait TextStore extends Store {
       |    type Stored    = String
       |    type Format[A] = Text[A]
       |  }
       |
       |  $main
       |}
       |""".stripMargin

  /**
    * Code that compiles only if `expr` is inferred as exactly `tpe`, since a Box is invariant.
    */
  def exactly(expr: String, tpe: String): String =
    s"\nfinal class Box[T](value: T)\nobject Exactly {\n  val inferred = Box($expr)\n  val exact: Box[$tpe] = inferred\n}\n"

  def lineOf(code: String, text: String): Int = code.linesIterator.indexWhere(_.contains(text)) + 1
}

abstract class CompileSuite extends munit.FunSuite {
  protected val guardError =
    "A guard can't reject the command, emit an event, schedule a command or run a transition, since it only decides whether the case applies: do it in the transition."

  // Scala adds this import suggestion because PureLogic has a given that builds a writer.
  protected val writerHint =
    "\n\nThe following import might make progress towards fixing the problem:\n\n  import purelogic.Rollback.WriterInScope.fromWriter\n\n"

  def assertCompiles(code: String)(using munit.Location): Unit = assertEquals(Snippets.compile(code), Nil)

  def assertErrors(code: String, expected: Snippets.Error*)(using munit.Location): Unit =
    assertEquals(Snippets.compile(code), expected.toList)

  def assertApplicationErrors(code: String, expected: Snippets.Error*)(using munit.Location): Unit =
    assertEquals(Snippets.compile(code, safe = false), expected.toList)

  def assertFails(code: String, expected: String)(using munit.Location): Unit = {
    val errors = Snippets.compile(code)
    assert(errors.exists(_.message.contains(expected)), s"no error contains '$expected':\n${errors.mkString("\n")}")
  }
}
