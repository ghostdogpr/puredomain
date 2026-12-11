package crucible.compile

import java.nio.file.{Files, Path}
import java.util.Comparator

import dotty.tools.dotc.Driver
import dotty.tools.dotc.reporting.StoreReporter

/**
  * Compiles snippets of user code as a user project compiles its main code, in safe mode, against the library.
  */
object Snippets {

  final case class Error(line: Int, message: String)

  // Main code in safe mode, as `userSettings` in the build sets it. Warnings don't fail the compilation, so that each test
  // sees only the errors it is about.
  private val options = List("-language:experimental.safe", "-color:never")

  /**
    * The errors of compiling `code`, with their lines counted from 1.
    */
  def compile(code: String): List[Error] = {
    val dir = Files.createTempDirectory("crucible-snippet")
    try {
      val source   = dir.resolve("Snippet.scala")
      Files.writeString(source, code)
      val reporter = new StoreReporter()
      val args     = options ++ List("-classpath", classpath, "-d", Files.createDirectory(dir.resolve("out")).toString, source.toString)
      new Driver().process(args.toArray, reporter)
      // The reporter keeps the latest error first. An error in code inlined from the library is at the inline call in the
      // user's code, as sbt reports it.
      reporter.allErrors.reverse.map(e => Error(if (e.pos.exists) e.pos.outermost.line + 1 else 0, e.message))
    } finally delete(dir)
  }

  // The build passes the classpath as a system property of the forked test JVM, whose own classpath holds sbt's worker.
  private lazy val classpath: String =
    sys.props.get("crucible.snippets.classpath").getOrElse(throw new IllegalStateException("Run the compile harness through sbt."))

  private def delete(dir: Path): Unit = {
    val paths = Files.walk(dir)
    try paths.sorted(Comparator.reverseOrder[Path]()).forEach(Files.delete(_))
    finally paths.close()
  }

  /**
    * An aggregate whose `Add` command is decided by `decide`, which can read `amount` and by default adds it and
    * replies with the new value, listed in a model. It extends Queries if it has `queries`. Its body and the model's
    * start with `members` and `modelMembers`.
    */
  def aggregate(
    decide: String = "val value = get.value + amount; set(State(value)); value",
    queries: String = "",
    members: String = "",
    modelMembers: String = ""
  ): String =
    s"""package snippet
       |
       |import crucible.{Aggregate, Model, Queries}
       |import purelogic.*
       |
       |sealed trait Person
       |case class Customer(id: String) extends Person
       |
       |object Counter extends ${if (queries.isEmpty) "Aggregate" else "Aggregate with Queries"} {
       |  type Id = String
       |  $members
       |  case class State(value: Int)
       |  case class Closed()
       |
       |  enum Command[+E, +A] extends crucible.Command[E, A] {
       |    case Add(amount: Int) extends Command[Closed, Int]
       |  }
       |
       |  def initial = State(0)
       |
       |  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
       |    case Command.Add(amount) =>
       |      $decide
       |  }
       |
       |  $queries
       |}
       |
       |object Counters extends Model {
       |  $modelMembers
       |  def aggregates = List(Counter)
       |}
       |""".stripMargin

  /**
    * The queries of an aggregate: a `Value` query, which `answer` answers, and a method `read` of the given result type.
    */
  def query(answer: String, result: String = "Read[E, A]"): String =
    s"""enum Query[+E, +A] extends crucible.Query[E, A] {
       |    case Value extends Query[Closed, Int]
       |  }
       |
       |  def read[E, A](query: Query[E, A]): $result = query match {
       |    case Query.Value => $answer
       |  }""".stripMargin

  /**
    * The line of the first line of `code` that contains `text`, counted from 1.
    */
  def lineOf(code: String, text: String): Int = code.linesIterator.indexWhere(_.contains(text)) + 1
}

abstract class CompileSuite extends munit.FunSuite {
  def assertCompiles(code: String)(using munit.Location): Unit = assertEquals(Snippets.compile(code), Nil)

  /**
    * Asserts that `code` fails to compile with exactly the errors `expected`.
    */
  def assertErrors(code: String, expected: Snippets.Error*)(using munit.Location): Unit =
    assertEquals(Snippets.compile(code), expected.toList)

  /**
    * Asserts that `code` fails to compile, with an error containing `expected`.
    */
  def assertFails(code: String, expected: String)(using munit.Location): Unit = {
    val errors = Snippets.compile(code)
    assert(errors.exists(_.message.contains(expected)), s"no error contains '$expected':\n${errors.mkString("\n")}")
  }
}
