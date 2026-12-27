package fixtures

import Document.{Command, Locked, NotAdmin}

import puredomain.Model
import puredomain.runtime.IdReuse
import puredomain.testkit.*

class ContextsSpec extends munit.FunSuite {
  private val ann = Editor("ann", admin = true)
  private val bob = Editor("bob", admin = false)

  private def newWiki() = TestRuntime(Wiki)

  test("a command reads the context it is sent with") {
    val runtime = newWiki()
    assertEquals(runtime.send(Document("home", Command.Edit), ann), Right(List("ann")))
    assertEquals(runtime.send(Document("home", Command.Edit), bob), Right(List("ann", "bob")))
  }

  test("a command can be refused for its context") {
    val runtime = newWiki()
    assertEquals(runtime.send(Document("home", Command.Lock), bob), Left(NotAdmin("bob")))
    assertEquals(runtime.send(Document("home", Command.Lock), ann), Right(()))
    assertEquals(runtime.send(Document("home", Command.Edit), ann), Left(Locked))
  }

  test("a command sent again with the same id but another context is refused, so that its sender can't get another one's reply") {
    val runtime = newWiki()
    runtime.send(Document("home", Command.Edit), ann, id = "1")
    assertEquals(intercept[IdReuse](runtime.send(Document("home", Command.Edit), bob, id = "1")), IdReuse("Document", "home", "1"))
  }

  test("a query reads the context it is asked with") {
    val runtime = newWiki()
    runtime.send(Document("home", Command.Edit), ann)
    assertEquals(runtime.query(Document.hasEdited("home"), ann), Right(true))
    assertEquals(runtime.query(Document.hasEdited("home"), bob), Right(false))
  }

  test("an aggregate that reads no context is sent commands without one, in a model whose other aggregate reads one") {
    val runtime = newWiki()
    assertEquals(runtime.send(Account(AccountId("alice"), Account.Command.Deposit(10))), Right(10))
    assertEquals(runtime.send(Account(AccountId("alice"), Account.Command.Deposit(5)), id = "1"), Right(15))
    assertEquals(runtime.query(Account.balance(AccountId("alice"))), Right(15))
  }

  test("a model lists the aggregates of a sequence, whatever the contexts that they read") {
    val listed: List[Stock.type | Room.type] = List(Stock, Room)
    val runtime                              = TestRuntime(Model(listed*))
    assertEquals(runtime.send(Stock("tea", Stock.Command.Restock(1))).isRight, true)
    assertEquals(runtime.send(Room(1, Room.Command.Book), Guest("ann")).isRight, true)
  }
}
