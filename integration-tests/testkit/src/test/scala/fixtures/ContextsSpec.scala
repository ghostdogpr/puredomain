package fixtures

import Document.{Command, Locked, NotAdmin}

import crucible.Model
import crucible.testkit.*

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

  test("a command sent again with the same id but another context fails, so that its sender can't get another one's reply") {
    val runtime = TestRuntime(Wiki)
    runtime.send(Document("home", Command.Edit), ann, id = "1")
    assertEquals(
      intercept[AssertionError](runtime.send(Document("home", Command.Edit), bob, id = "1")).getMessage,
      s"Document home was sent Edit from $bob with the id of Edit from $ann. Give each command its own id."
    )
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
    // So another caller who sends the same command with the same id gets the first reply.
    assertEquals(runtime.send(Account(AccountId("alice"), Account.Command.Deposit(5)), ann, id = "1"), Right(15))
    assertEquals(runtime.send(Account(AccountId("alice"), Account.Command.Deposit(5)), bob, id = "1"), Right(15))
    assertEquals(runtime.query(Account.balance(AccountId("alice")), bob), Right(15))
  }

  test("an aggregate that doesn't read the context decides without the caller's, when a sequence or generic code lists it") {
    def assemble[G <: Model.Member[Guest] & Singleton](members: List[G]) = Model[Guest](members*)
    val listed: List[Stock.type | Room.type]                             = List(Stock, Room)
    for (model <- List(Model[Guest](listed*), assemble(listed)))
      assertNoDiff(
        intercept[AssertionError](TestRuntime(model).send(Stock("tea", Stock.Command.Restock(-1)), Guest("ann"))).getMessage,
        """|Stock tea broke "the stock is never negative" with Restock(-1):
           |  before: State(0)
           |  after:  State(-1)
           |""".stripMargin
      )
  }

  test("a model with a context is sent each command and query with one") {
    assertNoDiff(
      compileErrors("""TestRuntime(Wiki).send(Document("home", Command.Edit))"""),
      """|error: The model's context is of type fixtures.Editor, so each command and query is sent with one.
         |TestRuntime(Wiki).send(Document("home", Command.Edit))
         |                                                      ^
         |""".stripMargin
    )
  }
}
