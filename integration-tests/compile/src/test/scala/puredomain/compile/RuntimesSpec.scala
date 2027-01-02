package puredomain.compile

import Snippets.{aggregate, application, lineOf, query, Error}

class RuntimesSpec extends CompileSuite {
  private val domain = aggregate(members =
    "case class Full(max: Int)\n" + query("fail(Full(1))", error = "Full") + "\n" + query("state.value", error = "Nothing")
      .replace("value(", "count(")
  )

  private def storageErrors(reasons: String*) = reasons.mkString("This model can't be stored:\n- ", "\n- ", "")

  test("a runtime is named from its model, and commands and queries with different rejections share an Abort that covers them") {
    assertApplicationErrors(
      domain + application("""def serve(counters: Runtime[Counters.type]): Either[Counter.Closed | Counter.Full, Int] = Abort {
                                                   |    counters.send(Counter("a", Counter.Command.Add(1)))
                                                   |    counters.send(Counter("a", Counter.Command.Add(1)), id = "1")
                                                   |    counters.query(Counter.value("a"))
                                                   |  }
                                                   |  def count(counters: Runtime[Counters.type]): Int = counters.query(Counter.count("a"))
                                                   |  def memory: Runtime[Counters.type] = Runtime(Counters, Store.inMemory())
                                                   |  def texts(store: Store): Runtime[Counters.type] = Runtime(Counters, store)""".stripMargin)
    )
  }

  test("an application rejects with orFail, as a domain does") {
    assertApplicationErrors(
      domain + application("""case class Unknown(name: String)
                             |  def find(names: Map[String, String], name: String)(using Abort[Unknown]): String = names.get(name).orFail(Unknown(name))
                             |  def parse(name: Either[Unknown, String])(using Abort[Unknown]): String = name.orFail""".stripMargin)
    )
  }

  test("a runtime runs an aggregate that says that it emits no event") {
    assertApplicationErrors(
      aggregate(members = "type Event = Nothing") + application("def memory = Runtime(Counters, Store.inMemory())")
    )
  }

  test("a command whose rejections no Abort covers fails where it is sent, whether there is none or one for others") {
    val uncovered = "This can be rejected with Closed. Call it in an Abort that covers them, as in Abort { ... }."
    val none      = domain + application("def serve(counters: Runtime[Counters.type]) = counters.send(Counter(\"a\", Counter.Command.Add(1)))")
    assertApplicationErrors(none, Error(lineOf(none, "def serve"), uncovered))
    val another   = domain + application("""def serve(counters: Runtime[Counters.type]): Either[Counter.Full, Int] = Abort {
                                         |    counters.query(Counter.value("a"))
                                         |    counters.send(Counter("a", Counter.Command.Add(1)), id = "1")
                                         |  }""".stripMargin)
    assertApplicationErrors(another, Error(lineOf(another, "id = \"1\""), uncovered))
  }

  test("commands and queries are sent with the context that their aggregate reads, which an error names, by the test runtime too") {
    def serve(context: String, arguments: (String, String))      =
      aggregate(members = query("state.value", error = "Nothing"), context = context) + application(
        List("Runtime", "TestRuntime")
          .map { runtime =>
            s"""def with$runtime(counters: $runtime[Counters.type])(using Abort[Any]) = {
               |  counters.send(Counter("a", Counter.Command.Add(1))${arguments(0)})
               |  counters.query(Counter.value("a")${arguments(1)})
               |}""".stripMargin
          }
          .mkString("import puredomain.testkit.*\n", "\n", "")
      )
    def check(context: String, arguments: String, error: String) = {
      val code  = serve(context, (arguments, arguments))
      val calls = code.linesIterator.zipWithIndex.collect { case (line, index) if line.contains("counters.") => index + 1 }.toList
      assertEquals(calls.size, 4)
      assertApplicationErrors(code, calls.map(Error(_, error))*)
    }
    check("Customer", "", "The aggregate or state machine reads a Customer as its context, so send this with one.")
    check("Customer", ", 5", "The aggregate or state machine reads a Customer as its context, and this is an Int.")
    check("Unit", ", Customer(\"ann\")", "The aggregate or state machine reads no context, so send this without one.")
    assertApplicationErrors(serve("Person", (", Customer(\"ann\")", ", User(\"bob\")")))
    check("Unit", ", \"1\"", "The aggregate or state machine reads no context, so send this without one.")
    // The second argument is read as the context.
    assertApplicationErrors(serve("String", (", \"ann\"", ", \"ann\"")))
  }

  test("what a model doesn't list is named where it is used, by the test runtime too") {
    val code = aggregate(members = query("state.value", error = "Nothing")).replace("(Counter)\n", "(Counter, Other)(Sums)\n") +
      """object Tally extends Aggregate[String, Unit] {
        |  case class State(value: Int)
        |  enum Command[+E, +A] { case Up extends Command[Nothing, Int] }
        |  def initial = State(0)
        |  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match { case Command.Up => state.value }
        |  def value(at: Id): Query[Nothing, Int] = query(at)(state.value)
        |}
        |object Other extends Aggregate[String, Unit] {
        |  case class State(value: Int)
        |  enum Command[+E, +A] { case Up extends Command[Nothing, Int] }
        |  def initial = State(0)
        |  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match { case Command.Up => state.value }
        |}
        |object Sums extends View[String, Int] { def initial = 0; val on = from(Counter) { case _ => () } }
        |object Ups extends View[String, Int] { def initial = 0; val on = from(Tally) { case _ => () } }
        |val Tallies = Model(Tally)(Ups)
        |""".stripMargin
    // A member that the model doesn't list is only reported once the code has no other errors.
    for (runtime <- List("Runtime", "TestRuntime")) {
      val own      = if (runtime == "TestRuntime") "state(Tally, \"a\")" else "lag(Tally)"
      val unlisted = code + application(s"""import puredomain.testkit.*
                                           |  def up(r: $runtime[Counters.type])(using Abort[Any]) = r.send(Tally("a", Tally.Command.Up))
                                           |  def ask(r: $runtime[Counters.type])(using Abort[Any]) = r.query(Tally.value("a"))
                                           |  def ups(r: $runtime[Counters.type]) = r.read(Ups("a"))
                                           |  def own(r: $runtime[Counters.type]) = r.$own
                                           |  def remove(r: $runtime[Counters.type]) = r.delete(Tally, "a")
                                           |  def page(r: $runtime[Counters.type]) = r.read(Ups.newest(1))""".stripMargin)
      val tally    = "Tally isn't listed by the model of this runtime. Add it to the model."
      val ups      = "Ups isn't listed by the model of this runtime. Add it to the model."
      assertApplicationErrors(
        unlisted,
        Error(lineOf(unlisted, "def up("), tally),
        Error(lineOf(unlisted, "def ask("), tally),
        Error(lineOf(unlisted, "def ups("), ups),
        Error(lineOf(unlisted, "def own("), tally),
        Error(lineOf(unlisted, "def remove("), tally),
        Error(lineOf(unlisted, "def page("), ups)
      )
    }
  }

  test("every type whose codec can't be derived is reported once, where the runtime is created, unless a codec is given there") {
    val model                                              =
      """package snippet
        |
        |import puredomain.*
        |
        |final class Seat(row: Int)
        |object Texts { opaque type Reason = Seat; opaque type Note = Seat }
        |
        |object Booking extends EventSourced[Seat, Seat] {
        |  final class State(val check: Int => Boolean)
        |  case class Taken()
        |  type Event = Texts.Note
        |  enum Command[+E, +A] { case Book extends Command[Taken | Seat, Seat]; case Leave extends Command[Texts.Reason, Unit] }
        |  def initial = new State(_ => true)
        |  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match { case Command.Book => id; case Command.Leave => () }
        |  def evolve(state: State, event: Event): State = state
        |}
        |object Bookings extends View[Seat, Int => Int] {
        |  def initial = identity
        |  val on = from(Booking) { case _ => () }
        |}
        |val Cinema = Model(Booking)(Bookings)
        |""".stripMargin
    val memory                                             = "def memory = Runtime(Cinema, Store.inMemory())"
    val code                                               = model + application(memory)
    def problem(what: String, tpe: String, reason: String) = s"$what, $tpe: $reason"
    val privateField                                       = "Getter or field 'row' of 'snippet.Seat' is private. It should be defined as 'val' or 'var' in the primary constructor."
    def functionBase(result: String)                       =
      s"Only sealed traits or abstract classes are supported as an ADT base. Please consider sealing the 'scala.Function1[scala.Int, scala.$result]' or provide a custom implicitly accessible codec for it."
    assertApplicationErrors(
      code,
      Error(
        lineOf(code, "def memory"),
        storageErrors(
          problem("Booking's context", "Seat", privateField),
          problem("Booking's Id", "Seat", privateField),
          problem("Booking's State", "State", functionBase("Boolean")),
          problem("Booking's Event", "Note", privateField),
          problem("a rejection of Booking.Book", "Seat", privateField),
          problem("the reply of Booking.Book", "Seat", privateField),
          problem("a rejection of Booking.Leave", "Reason", privateField),
          problem("Bookings's keys", "Seat", privateField),
          problem("Bookings's values", "Function1[Int, Int]", functionBase("Int"))
        )
      )
    )
    assertApplicationErrors(
      model + application(s"given codec: [A] => com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec[A] = ???\n  $memory")
    )
  }

  test("two rejections of a command with the same name can't be stored") {
    val code   = aggregate(members = "object Other { case class Closed() }").replace("Command[Closed, Int]", "Command[Closed | Other.Closed, Int]") +
      application("def memory = Runtime(Counters, Store.inMemory())")
    assertApplicationErrors(
      code,
      Error(
        lineOf(code, "def memory"),
        storageErrors("a rejection of Counter.Add, Closed: it is the name of 2 of its rejections, which are stored by name. Rename one.")
      )
    )
    val groups = aggregate(members = "case class Late()\n  type Access = Closed | Late\n  type Change = Late | Closed")
      .replace("Command[Closed, Int]", "Command[Access | Change, Int]")
    assertApplicationErrors(groups + application("def memory = Runtime(Counters, Store.inMemory())"))
  }

  test("two rejections of a command that only differ by type arguments can't be stored") {
    val code = aggregate().replace("Command[Closed, Int]", "Command[Seq[Int] | List[String], Int]") +
      application("def memory = Runtime(Counters, Store.inMemory())")
    assertApplicationErrors(
      code,
      Error(
        lineOf(code, "def memory"),
        storageErrors("a rejection of Counter.Add, Seq[Int]: it can't be told apart from List[String] when it is stored.")
      )
    )
    for (rejection <- List("BitSet | Set[String]", "Set[String] | BitSet"))
      assertApplicationErrors(
        aggregate().replace("Command[Closed, Int]", s"Command[${rejection.replace("BitSet", "scala.collection.immutable.BitSet")}, Int]") +
          application("def memory = Runtime(Counters, Store.inMemory())")
      )
  }

  test("a model with two members of the same name, a view or a policy too, is refused where the runtime is created") {
    for (member <- List("View[Int, Int] { def initial = 0", "Policy() {")) {
      val same = aggregate().replace("Model(Counter)", "Model(Counter)(Other.Counter)") +
        s"object Other { object Counter extends $member; val on = from(snippet.Counter) { case _ => () } } }" +
        application("def memory = Runtime(Counters, Store.inMemory())")
      assertApplicationErrors(same.replace("; val on =", """; override val storageName = "OtherCounter"; val on ="""))
      assertApplicationErrors(
        same,
        Error(
          lineOf(same, "def memory"),
          "The model lists snippet.Counter and snippet.Other.Counter, which would both be stored as Counter. Rename one."
        )
      )
    }
  }

  test("a member that is declared inside a class or a method is refused where the runtime is created") {
    for ((start, end) <- List("class Holder {" -> "}", "object Holder { def hold(): Unit = {" -> "println(memory) } }")) {
      val code = aggregate()
        .replace("import puredomain.*", "import puredomain.*, puredomain.runtime.*")
        .replace("object Counter", s"$start\nobject Counter") + s"def memory = Runtime(Counters, Store.inMemory())\n$end"
      assertApplicationErrors(
        code,
        Error(
          lineOf(code, "def memory"),
          storageErrors("Counter: it is declared inside a class or a method. Declare it at the top level or in an object.")
        )
      )
    }
  }

  test("a runtime needs the own type of its model") {
    val code = domain +
      application("def runAnyModel[G <: Decider](model: Model[G, Nothing]) = Runtime(model, Store.inMemory())")
    assertApplicationErrors(
      code,
      Error(
        lineOf(code, "def runAnyModel"),
        "The members of the model are unknown here, since its type lists G, which isn't an object. Declare the model as a val whose type lists its objects, such as val Shop = Model(Order)."
      )
    )
  }
}
