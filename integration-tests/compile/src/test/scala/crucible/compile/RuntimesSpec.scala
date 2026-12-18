package crucible.compile

import Snippets.{aggregate, application, lineOf, query, Error}

class RuntimesSpec extends CompileSuite {
  private val domain = aggregate(members =
    "case class Full(max: Int)\n" + query("fail(Full(1))", error = "Full") + "\n" + query("state.value", error = "Nothing")
      .replace("value(", "count(")
  )

  private def storageErrors(reasons: String*) = reasons.mkString("This model can't be stored:\n- ", "\n- ", "")

  test("a runtime is named from its model, and commands and queries with different rejections share an Abort that covers them") {
    assertApplicationErrors(domain + application("""def serve(counters: Runtime[Counters.type]): Either[Counter.Closed | Counter.Full, Int] = Abort {
                                                   |    counters.send(Counter("a", Counter.Command.Add(1)))
                                                   |    counters.send(Counter("a", Counter.Command.Add(1)), id = "1")
                                                   |    counters.query(Counter.value("a"))
                                                   |  }
                                                   |  def count(counters: Runtime[Counters.type]): Int = counters.query(Counter.count("a"))
                                                   |  def memory: Runtime[Counters.type] = Runtime(Counters, Store.inMemory())
                                                   |  def texts(store: TextStore): Runtime[Counters.type] = Runtime(Counters, store)""".stripMargin))
  }

  test("a command whose rejections no Abort covers fails where it is sent, whether there is none or one for others") {
    val closed  = "This can be rejected with Closed. Call it in an Abort that covers them, as in Abort { ... }."
    val none    = domain + application("def serve(counters: Runtime[Counters.type]) = counters.send(Counter(\"a\", Counter.Command.Add(1)))")
    assertApplicationErrors(none, Error(lineOf(none, "def serve"), closed))
    val another = domain + application("""def serve(counters: Runtime[Counters.type]): Either[Counter.Full, Int] = Abort {
                                         |    counters.query(Counter.value("a"))
                                         |    counters.send(Counter("a", Counter.Command.Add(1)), id = "1")
                                         |  }""".stripMargin)
    assertApplicationErrors(another, Error(lineOf(another, "id = \"1\""), closed))
  }

  test("a command is sent with the context of the model, whatever its type") {
    val code = aggregate(context = "Unit", model = "Customer") +
      application("def serve(counters: Runtime[Counters.type])(using Abort[Any]) = counters.send(Counter(\"a\", Counter.Command.Add(1)))")
    assertApplicationErrors(
      code,
      Error(lineOf(code, "def serve"), "The model's context is of type snippet.Customer, so each command and query is sent with one.")
    )
    // The second argument is the context, and not an id.
    assertApplicationErrors(
      aggregate(model = "String") +
        application("def serve(counters: Runtime[Counters.type])(using Abort[Any]) = counters.send(Counter(\"a\", Counter.Command.Add(1)), \"ann\")")
    )
  }

  test("what a model doesn't list, and a context of another type, are named where they are used, by the test runtime too") {
    val code = aggregate(members = query("state.value", error = "Nothing"), model = "Customer").replace("(Counter)\n", "(Counter)(Sums)\n") +
      """object Tally extends Aggregate[String, Unit] {
        |  case class State(value: Int)
        |  enum Command[+E, +A] { case Up extends Command[Nothing, Int] }
        |  def initial = State(0)
        |  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match { case Command.Up => state.value }
        |}
        |object Sums extends View[String, Int] { def initial = 0; val on = from(Counter) { case _ => () } }
        |object Ups extends View[String, Int] { def initial = 0; val on = from(Tally) { case _ => () } }
        |val Tallies = Model[Customer](Tally)(Ups)
        |""".stripMargin
    // An aggregate or a view that the model doesn't list is reported once the code has no other errors.
    for (runtime <- List("Runtime", "TestRuntime")) {
      // Only the test runtime reads the state of an instance.
      val state    = if (runtime == "TestRuntime") "\n  def look(r: TestRuntime[Counters.type]) = r.state(Tally, \"a\")" else ""
      val unlisted = code + application(s"""import crucible.testkit.*
                                           |  def up(r: $runtime[Counters.type])(using Abort[Any]) = r.send(Tally("a", Tally.Command.Up), Customer("ann"))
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
      val mistyped = code + application(s"""import crucible.testkit.*
                                           |  def send(r: $runtime[Counters.type])(using Abort[Any]) = r.send(Counter("a", Counter.Command.Add(1)), 5)
                                           |  def ask(r: $runtime[Counters.type])(using Abort[Any]) = r.query(Counter.value("a"), 5)""".stripMargin)
      assertApplicationErrors(
        mistyped,
        Error(lineOf(mistyped, "def send("), "Found:    (5 : Int)\nRequired: snippet.Customer"),
        Error(lineOf(mistyped, "def ask("), "Found:    (5 : Int)\nRequired: snippet.Customer")
      )
    }
  }

  test("everything that a store can't keep is reported once, where the runtime is created") {
    val code                                     =
      """package snippet
        |
        |import crucible.*
        |
        |final class Seat(val row: Int)
        |object Texts { opaque type Reason = String; opaque type Note = String }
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
        |val Cinema = Model[Seat](Booking)(Bookings)
        |""".stripMargin +
        application("def texts(store: TextStore) = Runtime(Cinema, store)\n  def memory = Runtime(Cinema, Store.inMemory())")
    def missingFormat(what: String, tpe: String) = s"$what, $tpe: the store has no format for it."
    assertApplicationErrors(
      code,
      Error(
        lineOf(code, "def texts"),
        storageErrors(
          missingFormat("the context", "Seat"),
          missingFormat("Booking's Id", "Seat"),
          missingFormat("Booking's State", "State"),
          missingFormat("Booking's Event", "Note"),
          missingFormat("a rejection of Booking.Book", "Seat"),
          missingFormat("the reply of Booking.Book", "Seat"),
          missingFormat("a rejection of Booking.Leave", "Reason"),
          missingFormat("Bookings's keys", "Seat"),
          missingFormat("Bookings's values", "Function1[Int, Int]")
        )
      )
    )
  }

  test("the reason that a derived format gives is reported with the type") {
    val code = aggregate()
      .replace("case class State(value: Int) {", "class State(val value: Int) {")
      .replace("State(value + amount)", "new State(value + amount)")
      .replace("def initial = State(0)", "def initial = new State(0)") +
      application("""final class Derived[A] extends Store.Format[A, String] {
                    |    def encode(value: A): String  = value.toString
                    |    def decode(stored: String): A = sys.error(stored)
                    |  }
                    |  trait Deriving { inline given derived: [A] => Derived[A] = compiletime.error("a field isn't a text.") }
                    |  object Derived extends Deriving { given text: [A <: java.io.Serializable | AnyVal] => Derived[A] = new Derived[A] }
                    |  trait DerivedStore extends Store { type Stored = String; type Format[A] = Derived[A] }
                    |  def texts(store: DerivedStore) = Runtime(Counters, store)""".stripMargin)
    assertApplicationErrors(code, Error(lineOf(code, "def texts"), storageErrors("Counter's State, State: a field isn't a text.")))
  }

  test("two rejections of a command with the same name can't be stored") {
    val code = aggregate(members = "object Other { case class Closed() }").replace("Command[Closed, Int]", "Command[Closed | Other.Closed, Int]") +
      application("def memory = Runtime(Counters, Store.inMemory())")
    assertApplicationErrors(
      code,
      Error(
        lineOf(code, "def memory"),
        storageErrors("a rejection of Counter.Add, Closed: it is the name of 2 of its rejections, which are stored by name. Rename one.")
      )
    )
  }

  test("a model with two members of the same name, a view or a policy too, is refused where the runtime is created") {
    for (member <- List("View[Int, Int] { def initial = 0", "Policy[Unit] {")) {
      val same = aggregate().replace("Model[Unit](Counter)", "Model[Unit](Counter)(Other.Counter)") +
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

  test("a runtime of a model with policies is given the capabilities that they call") {
    val code = aggregate().replace("Model[Unit](Counter)", "Model[Unit](Counter)(Billing)") +
      """trait Payments { def charge(counter: String)(using CallKey): Int }
        |object Payments extends Capability[Payments]
        |object Billing extends Policy[Payments] { val on = from(Counter) { case _ => () } }
        |""".stripMargin +
      application("""final class Card extends Payments { def charge(counter: String)(using call: CallKey): Int = 1 }
                    |  def memory = Runtime(Counters, Store.inMemory(), new Card)
                    |  def texts(store: TextStore) = Runtime(Counters, store, new Card)""".stripMargin)
    assertApplicationErrors(code)
  }

  test("a runtime needs the own types of its model and of its store") {
    val code = domain + application(
      """def runOnAnyStore(store: Store) = Runtime(Counters, store)
                                      |  def runAnyModel[G <: Model.Member[Unit]](model: Model[Unit, G, Nothing]) = Runtime(model, Store.inMemory())""".stripMargin
    )
    assertApplicationErrors(
      code,
      Error(
        lineOf(code, "def runOnAnyStore"),
        "The type of the store doesn't say how it stores values. Give the runtime a store whose type is its own, such as InMemoryStore, instead of Store."
      ),
      Error(
        lineOf(code, "def runAnyModel"),
        "The members of the model are unknown here, since its type lists G, which isn't an object. Declare the model as a val whose type lists its objects, such as val Shop = Model[Customer](Order)."
      )
    )
  }
}
