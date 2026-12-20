package crucible.compile

import Snippets.{aggregate, application, lineOf, query, Error}

class RuntimesSpec extends CompileSuite {
  private val domain = aggregate(members =
    "case class Full(max: Int)\n" + query("fail(Full(1))", error = "Full") + "\n" + query("state.value", error = "Nothing")
      .replace("value(", "count(")
  )

  private def storageErrors(reasons: String*) = reasons.mkString("This model can't be stored:\n- ", "\n- ", "")

  test("a runtime is named from its model, and commands and queries with different rejections share an Abort that covers them") {
    assertApplicationErrors(
      domain + application("""def serve(counters: Runtime[Counters.type]): Either[Counter.Closed | Counter.Full | IdReuse, Int] = Abort {
                                                   |    counters.send(Counter("a", Counter.Command.Add(1)))
                                                   |    counters.send(Counter("a", Counter.Command.Add(1)), id = "1")
                                                   |    counters.query(Counter.value("a"))
                                                   |  }
                                                   |  def count(counters: Runtime[Counters.type]): Int = counters.query(Counter.count("a"))
                                                   |  def memory: Runtime[Counters.type] = Runtime(Counters, Store.inMemory())
                                                   |  def texts(store: Store): Runtime[Counters.type] = Runtime(Counters, store)""".stripMargin)
    )
  }

  test("a runtime runs an aggregate that says that it emits no event") {
    assertApplicationErrors(
      aggregate(members = "type Event = Nothing") + application("def memory = Runtime(Counters, Store.inMemory())")
    )
  }

  test("a command whose rejections no Abort covers fails where it is sent, whether there is none or one for others") {
    def errorOf(rejections: String) = s"This can be rejected with $rejections. Call it in an Abort that covers them, as in Abort { ... }."
    val none                        = domain + application("def serve(counters: Runtime[Counters.type]) = counters.send(Counter(\"a\", Counter.Command.Add(1)))")
    assertApplicationErrors(none, Error(lineOf(none, "def serve"), errorOf("Closed")))
    val another                     = domain + application("""def serve(counters: Runtime[Counters.type]): Either[Counter.Full, Int] = Abort {
                                         |    counters.query(Counter.value("a"))
                                         |    counters.send(Counter("a", Counter.Command.Add(1)), id = "1")
                                         |  }""".stripMargin)
    assertApplicationErrors(another, Error(lineOf(another, "id = \"1\""), errorOf("Closed | IdReuse")))
    // A command that has no rejection of its own.
    val once                        = aggregate().replace("Command[Closed, Int]", "Command[Nothing, Int]") +
      application("def serve(counters: Runtime[Counters.type]) = counters.send(Counter(\"a\", Counter.Command.Add(1)), id = \"1\")")
    assertApplicationErrors(once, Error(lineOf(once, "def serve"), errorOf("IdReuse")))
  }

  test("commands and queries are sent with the context that their aggregate reads, which an error names, by the test runtime too") {
    def serve(runtime: String, context: String, calls: String) =
      aggregate(members = query("state.value", error = "Nothing"), context = context) +
        application(s"import crucible.testkit.*\n  def serve(counters: $runtime[Counters.type])(using Abort[Any]) = {\n$calls\n}")
    val add                                                    = """counters.send(Counter("a", Counter.Command.Add(1))"""
    val value                                                  = """counters.query(Counter.value("a")"""
    for (runtime <- List("Runtime", "TestRuntime")) {
      def check(context: String, arguments: String, error: String) = {
        val code = serve(runtime, context, s"$add$arguments)\n$value$arguments)")
        assertApplicationErrors(code, Error(lineOf(code, add), error), Error(lineOf(code, value), error))
      }
      check("Customer", "", "The aggregate or state machine reads a Customer as its context, so send this with one.")
      check("Customer", ", 5", "The aggregate or state machine reads a Customer as its context, and this is an Int.")
      check("Unit", ", Customer(\"ann\")", "The aggregate or state machine reads no context, so send this without one.")
      assertApplicationErrors(serve(runtime, "Person", s"$add, Customer(\"ann\"))\n$value, User(\"bob\"))"))
      // The second argument is the context, and not an id.
      assertApplicationErrors(serve(runtime, "String", s"$add, \"ann\")\n$value, \"ann\")"))
    }
  }

  test("what a model doesn't list is named where it is used, by the test runtime too") {
    val code = aggregate(members = query("state.value", error = "Nothing")).replace("(Counter)\n", "(Counter)(Sums)\n") +
      """object Tally extends Aggregate[String, Unit] {
        |  case class State(value: Int)
        |  enum Command[+E, +A] { case Up extends Command[Nothing, Int] }
        |  def initial = State(0)
        |  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match { case Command.Up => state.value }
        |}
        |object Sums extends View[String, Int] { def initial = 0; val on = from(Counter) { case _ => () } }
        |object Ups extends View[String, Int] { def initial = 0; val on = from(Tally) { case _ => () } }
        |val Tallies = Model(Tally)(Ups)
        |""".stripMargin
    // An aggregate or a view that the model doesn't list is reported once the code has no other errors.
    for (runtime <- List("Runtime", "TestRuntime")) {
      // Only the test runtime reads the state of an instance.
      val state    = if (runtime == "TestRuntime") "\n  def look(r: TestRuntime[Counters.type]) = r.state(Tally, \"a\")" else ""
      val unlisted = code + application(s"""import crucible.testkit.*
                                           |  def up(r: $runtime[Counters.type])(using Abort[Any]) = r.send(Tally("a", Tally.Command.Up))
                                           |  def ups(r: $runtime[Counters.type]) = r.read(Ups("a"))$state""".stripMargin)
      val tally    = "Tally isn't listed by the model of this runtime. Add it to the model."
      assertApplicationErrors(
        unlisted,
        List(
          Error(lineOf(unlisted, "def up("), tally),
          Error(lineOf(unlisted, "def ups("), "Ups isn't listed by the model of this runtime. Add it to the model.")
        ) ++
          Option.when(state.nonEmpty)(Error(lineOf(unlisted, "def look("), tally))*
      )
    }
  }

  test("every type whose codec can't be derived is reported once, where the runtime is created, unless a codec is given there") {
    val model                                              =
      """package snippet
        |
        |import crucible.*
        |
        |final class Seat(row: Int)
        |object Texts { opaque type Reason = Seat; opaque type Note = Seat }
        |
        |object Booking extends Aggregate[Seat, Seat] {
        |  final class State(val check: Int => Boolean)
        |  case class Taken()
        |  type Event = Texts.Note
        |  enum Command[+E, +A] { case Book extends Command[Taken | Seat, Seat]; case Leave extends Command[Texts.Reason, Unit] }
        |  def initial = new State(_ => true)
        |  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match { case Command.Book => id; case Command.Leave => () }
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
    // The same one in two groups has one name.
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
    // A type without arguments can be told apart from another type of its family.
    for (rejection <- List("BitSet | Set[String]", "Set[String] | BitSet"))
      assertApplicationErrors(
        aggregate().replace("Command[Closed, Int]", s"Command[${rejection.replace("BitSet", "scala.collection.immutable.BitSet")}, Int]") +
          application("def memory = Runtime(Counters, Store.inMemory())")
      )
  }

  test("a model with two members of the same name, a view or a policy too, is refused where the runtime is created") {
    for (member <- List("View[Int, Int] { def initial = 0", "Policy[Unit] {")) {
      val same = aggregate().replace("Model(Counter)", "Model(Counter)(Other.Counter)") +
        s"object Other { object Counter extends $member; val on = from(snippet.Counter) { case _ => () } } }" +
        application("def memory = Runtime(Counters, Store.inMemory())")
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
        .replace("import crucible.*", "import crucible.*, crucible.runtime.*")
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

  test("a runtime of a model with policies is given the capabilities that they call") {
    val code = aggregate().replace("Model(Counter)", "Model(Counter)(Billing)") +
      """trait Payments { def charge(counter: String)(using CallKey): Int }
        |object Payments extends Capability[Payments]
        |object Billing extends Policy[Payments] { val on = from(Counter) { case _ => () } }
        |""".stripMargin +
      application("""final class Card extends Payments { def charge(counter: String)(using call: CallKey): Int = 1 }
                    |  def memory = Runtime(Counters, Store.inMemory(), new Card)""".stripMargin)
    assertApplicationErrors(code)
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
