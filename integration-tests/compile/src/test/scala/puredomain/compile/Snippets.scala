package puredomain.compile

import java.nio.file.{Files, Path}
import java.util.Comparator

import dotty.tools.dotc.Driver
import dotty.tools.dotc.core.Contexts.{atPhaseBeforeTransforms, Context}
import dotty.tools.dotc.core.Decorators.{toTermName, toTypeName}
import dotty.tools.dotc.core.Symbols.defn
import dotty.tools.dotc.reporting.StoreReporter
import dotty.tools.dotc.util.SourcePosition
import dotty.tools.io.AbstractFile

object Snippets {

  final case class Error(line: Int, message: String)

  private val safeMode = "-language:experimental.safe"

  // Warnings don't fail the compilation, so that each test sees only the errors it is about.
  private val options = List("-color:never", "-Xcheck-macros")

  def compile(code: String, safe: Boolean = true): List[Error] = compile(code, if (safe) domainCompiler else applicationCompiler)

  private def compile(code: String, compiler: Compiler): List[Error] = {
    val dir = Files.createTempDirectory("puredomain-snippet")
    try {
      val source   = dir.resolve("Snippet.scala")
      Files.writeString(source, code)
      val reporter = new StoreReporter()
      compiler.compile(source, Files.createDirectory(dir.resolve("out")), reporter)

      // Reverse the reporter's newest-first order and point inline errors at the user's call site, as sbt does.
      def line(pos: SourcePosition): Int =
        if (!pos.exists) 0 else if (pos.source.file.jpath == source || !pos.outer.exists) pos.line + 1 else line(pos.outer)
      reporter.allErrors.reverse.map(e => Error(line(e.pos), e.message))
    } finally delete(dir)
  }

  private lazy val domainCompiler      = {
    val compiler = new Compiler(safeMode :: options)
    // Scala misses the capabilities of the methods of an instance that the first run of a compiler didn't call.
    compile(bank(transfer, others = payment), compiler): Unit
    compiler
  }
  private lazy val applicationCompiler = new Compiler(options)

  // Reused, since loading the libraries is slow.
  final private class Compiler(options: List[String]) extends Driver {
    private val root     =
      setup((options ++ List("-classpath", classpath)).toArray, initCtx.fresh).fold(throw new IllegalStateException("Wrong options."))(_._2)
    private val compiler = newCompiler(using root)

    override protected def sourcesRequired: Boolean = false

    def compile(source: Path, out: Path, reporter: StoreReporter): Unit = {
      given Context = root.fresh.setReporter(reporter).setSetting(root.settings.outputDir, AbstractFile.getDirectory(out, ""))
      compiler.newRun.compile(List(AbstractFile.getFile(source)))
      forget("snippet")
    }

    // Hides a snippet's definitions from the next ones.
    private def forget(name: String)(using Context): Unit = atPhaseBeforeTransforms {
      val root = defn.RootClass.asClass.classDenot
      List(name.toTermName, name.toTypeName).map(root.info.decls.lookup(_)).filter(_.exists).foreach(root.delete(_))
    }
  }

  private lazy val classpath: String =
    sys.props.get("puredomain.snippets.classpath").getOrElse(throw new IllegalStateException("Run the compile harness through sbt."))

  private def delete(dir: Path): Unit = {
    val paths = Files.walk(dir)
    try paths.sorted(Comparator.reverseOrder[Path]()).forEach(Files.delete(_))
    finally paths.close()
  }

  def aggregate(
    decide: String = "set(state.add(amount)); state.value",
    members: String = "",
    context: String = "Unit",
    parent: String = "Aggregate"
  ): String =
    s"""package snippet
       |
       |import puredomain.*
       |
       |sealed trait Person
       |case class Customer(id: String) extends Person
       |case class User(id: String) extends Person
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
       |val Counters = Model(Counter)
       |""".stripMargin

  def query(answer: String, error: String = "Closed"): String =
    s"""def value(at: Id): Query[$error, Int] = query(at) {
       |    $answer
       |  }""".stripMargin

  def bank(
    body: String,
    header: String = "Account",
    command: String = "case class Command(from: AccountId, to: AccountId, amount: Int)",
    others: String = ""
  ): String =
    s"""package snippet
       |
       |import puredomain.*
       |
       |case class AccountId(value: String)
       |case class SameAccount(account: AccountId)
       |case class InvalidAmount(amount: Int)
       |case class Insufficient(balance: BigInt)
       |case class Closed()
       |case class Customer(id: String)
       |
       |object Account extends Aggregate[AccountId, Unit] {
       |  case class State(balance: BigInt) {
       |    def deposit(amount: Int): State  = State(balance + amount)
       |    def withdraw(amount: Int): State = State(balance - amount)
       |  }
       |  enum Command[+E, +A] {
       |    case Deposit(amount: Int)  extends Command[InvalidAmount, BigInt]
       |    case Withdraw(amount: Int) extends Command[InvalidAmount | Insufficient, BigInt]
       |    case Close                 extends Command[Closed, Unit]
       |  }
       |  def initial = State(0)
       |  def isOpen: Rule[Closed] = ensure(state.balance >= 0, Closed())
       |  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
       |    case Command.Deposit(amount)  =>
       |      ensure(amount > 0, InvalidAmount(amount))
       |      update(_.deposit(amount))
       |      state.balance
       |    case Command.Withdraw(amount) =>
       |      ensure(amount > 0, InvalidAmount(amount))
       |      ensure(state.balance >= amount, Insufficient(state.balance))
       |      update(_.withdraw(amount))
       |      state.balance
       |    case Command.Close            => isOpen
       |  }
       |}
       |
       |object Order extends EventSourced[String, Customer] {
       |  case class State()
       |  enum Command[+E, +A] { case Pay extends Command[Nothing, Unit] }
       |  def initial = State()
       |  def evolve(state: State, event: Event) = state
       |  def isCustomer: Rule[Closed] = ensure(context.id == id, Closed())
       |  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match { case Command.Pay => () }
       |}
       |
       |object Door extends StateMachine[String, Unit] {
       |  case object Stuck
       |  enum State { case Shut, Open }
       |  enum Command { case Push }
       |  val machine = states(State.Shut) { case State.Shut => { case Command.Push => State.Open } }
       |}
       |
       |object Transfer extends Transaction($header) {
       |  import Account.Command.{Close, Deposit, Withdraw}
       |  $command
       |  type Error = SameAccount | InvalidAmount | Insufficient
       |  type Reply = BigInt
       |
       |  def handle(command: Command) = command match {
       |    case Command(from, to, amount) =>
       |      $body
       |  }
       |}
       |
       |val Bank = Model(Account, Order, Door, Transfer)
       |$others
       |""".stripMargin

  val transfer: String =
    """ensure(from != to, SameAccount(from))
      |      val (payer, payee) = (Account(from), Account(to))
      |      val left = payer.handle(Withdraw(amount))
      |      payee.handle(Deposit(amount))
      |      left""".stripMargin

  val payment: String =
    """object Pay extends Transaction(Order, Door) {
      |  case class Command(order: String)
      |  type Error = Closed | Door.NotAllowed
      |  type Reply = Order.State
      |  private def push(door: Door.OpenInstance): Decide[Door.NotAllowed, Unit] = door.handle(Door.Command.Push)
      |  def handle(command: Command) = {
      |    val order = Order(command.order)
      |    order.ensure(Order.isCustomer, Customer("ann"))
      |    order.handle(Order.Command.Pay, Customer("ann"))
      |    push(Door(command.order))
      |    order.state
      |  }
      |}""".stripMargin

  def machine(
    transitions: String = "case Idle => { case Start => Playing(0) }\n    case Playing(at) => { case Stop => Done }",
    moreStates: String = "",
    commands: String = "case Start\n    case Pause\n    case Stop",
    members: String = ""
  ): String =
    s"""package snippet
       |
       |import puredomain.*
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
       |val Players = Model(Player)
       |""".stripMargin

  def application(main: String): String =
    s"""
       |object Application {
       |  import puredomain.runtime.*
       |
       |  $main
       |}
       |""".stripMargin

  // Only compiles if `expr` is inferred as exactly `tpe`, since a Box is invariant.
  def exactly(expr: String, tpe: String): String =
    s"\nfinal class Box[T](value: T)\nobject Exactly {\n  val inferred = Box($expr)\n  val exact: Box[$tpe] = inferred\n}\n"

  def lineOf(code: String, text: String): Int = code.linesIterator.indexWhere(_.contains(text)) + 1
}

abstract class CompileSuite extends munit.FunSuite {
  protected val guardError =
    "A guard can't reject the command, emit an event, schedule a command or run a transition, since it only decides whether the case applies: do it in the transition."

  protected val updateError = "The state can only be changed inside a command or a method returning Decide."

  protected val emitError = "Events can only be emitted inside a command, a transition or a method returning Decide."

  protected val readError =
    "state can only be read inside a command, a query, queryAll, queryAllBy, a transition or a rule (a method returning Rule, Read or Decide)."

  protected val callError =
    "id, context and now can only be read inside a command, a query, a transition, a rule (a method returning Rule, Read or Decide), onCommand, onEvent or a state machine's onTransition. queryAll and queryAllBy only read state."

  protected def unlisted(rejection: String, declaration: String): String =
    s"This rejects with $rejection, so add it to $declaration, or to the type of the method that calls this."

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
