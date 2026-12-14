package fixtures

import Document.{Command, Locked, NotAdmin}

import crucible.testkit.TestRuntime

class ContextsSpec extends munit.FunSuite {
  private val ann = Editor("ann", admin = true)
  private val bob = Editor("bob", admin = false)

  test("a command reads the context it is sent with") {
    val runtime = TestRuntime(Wiki)
    assertEquals(runtime.send(Document("home", Command.Edit), ann), Right(List("ann")))
    assertEquals(runtime.send(Document("home", Command.Edit), bob), Right(List("ann", "bob")))
  }

  test("a command can be refused for its context") {
    val runtime = TestRuntime(Wiki)
    assertEquals(runtime.send(Document("home", Command.Lock), bob), Left(NotAdmin("bob")))
    assertEquals(runtime.send(Document("home", Command.Lock), ann), Right(()))
    assertEquals(runtime.send(Document("home", Command.Edit), ann), Left(Locked))
  }

  test("a query reads the context it is asked with") {
    val runtime = TestRuntime(Wiki)
    runtime.send(Document("home", Command.Edit), ann)
    assertEquals(runtime.query(Document.hasEdited("home"), ann), Right(true))
    assertEquals(runtime.query(Document.hasEdited("home"), bob), Right(false))
  }

  test("an aggregate that doesn't read the context is sent commands with one in a model that has one") {
    val runtime = TestRuntime(Wiki)
    assertEquals(runtime.send(Account(AccountId("alice"), Account.Command.Deposit(10)), ann), Right(10))
    assertEquals(runtime.query(Account.balance(AccountId("alice")), bob), Right(10))
  }

  test("a model with a context is sent each command and query with one") {
    assertNoDiff(
      compileErrors("""TestRuntime(Wiki).send(Document("home", Command.Edit))"""),
      """|error: The model's context is of type fixtures.Editor, so each command and query is sent with one.
         |TestRuntime(Wiki).send(Document("home", Command.Edit))
         |                                                     ^
         |""".stripMargin
    )
  }
}
