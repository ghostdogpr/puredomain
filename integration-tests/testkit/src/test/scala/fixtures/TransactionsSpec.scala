package fixtures

import puredomain.*
import puredomain.runtime.IdReuse
import puredomain.testkit.*

class TransactionsSpec extends munit.FunSuite {
  private val (ann, bob) = (AccountId("ann"), AccountId("bob"))

  private def newBank(balance: Int) = {
    val runtime = TestRuntime(Banking)
    runtime.send(Account(ann, Account.Command.Deposit(balance)))
    runtime
  }

  private def newOutings(points: Int) = {
    val runtime = TestRuntime(Outings)
    runtime.send(Account(ann, Account.Command.Deposit(40)))
    runtime.send(Points("ann", Points.Command.Earn(points)))
    runtime
  }

  test("a transaction changes all its instances, and the reply of one command goes to the next") {
    val runtime = newOutings(points = 100)
    assertEquals(runtime.send(Outing("b1", "ann", 1)), Right(80))
    assertEquals(runtime.send(Outing("b2", "ann", 2)), Right(70))
    assertEquals(runtime.state(Booking, "b1"), Booking.State.Requested(1))
    assertEquals(runtime.state(Account, ann).balance, 10)
    assertEquals(runtime.state(Points, "ann").balance, 70)
  }

  test("a rejection of the transaction or of any of its commands saves nothing") {
    val (bank, outings) = (newBank(balance = 10), newOutings(points = 25))
    assertEquals(bank.send(Transfer(ann, ann, 5)), Left(SameAccount(ann)))
    assertEquals(bank.send(Transfer(ann, bob, 11)), Left(Account.Insufficient(ann, 10)))
    assertEquals(bank.send(Total(List(ann, bob))), Right(10))
    assertEquals(outings.send(Outing("b1", "ann", 1)), Right(5))
    assertEquals(outings.send(Outing("b1", "ann", 1)), Left(Booking.NotAllowed(Booking.State.Requested(1), Booking.Command.Request(1))))
    assertEquals(outings.send(Outing("b2", "ann", 2)), Left(Points.NotEnough(5)))
    assertEquals(outings.state(Booking, "b2"), Booking.State.New)
    assertEquals(outings.state(Account, ann).balance, 20)
    assertEquals(outings.read(Activity("ann")), List("earned 25", "spent 20"))
  }

  test("an id gives the same instance each time, which has the changes of the earlier commands") {
    val runtime = newBank(balance = 10)
    assertEquals(runtime.send(Share(5, List(ann, bob, ann))), Right(List(15, 5, 20)))
    // The instance is still the one that the store has, whatever the number of commands.
    assertEquals(runtime.send(Account(ann, Account.Command.Withdraw(20))), Right(0))
  }

  test("a transaction gives each instance its context, and its events and scheduled commands are those of the commands that it sends") {
    val runtime          = TestRuntime(Press)
    val (editor, writer) = (Editor("ann", admin = true), Editor("bob", admin = false))
    assertEquals(runtime.send(Publishing("home", writer)), Left(Document.NotAdmin("bob")))
    assertEquals(runtime.send(Publishing("home", editor)), Right(List("ann", "robot")))
    assertEquals(runtime.send(Publishing("home", editor)), Left(Reminder.AlreadyStarted))
    runtime.advance(23.hours)
    assertEquals(runtime.read(Reminded("ann")), Nil)
    runtime.advance(1.hour)
    assertEquals(runtime.read(Reminded("ann")), List("home"))
  }

  test("a transaction with a command that breaks an invariant saves nothing and fails, even if a later command would repair it") {
    val runtime = TestRuntime(Bundles)
    assertNoDiff(
      intercept[AssertionError](runtime.send(Bundle("tea"))).getMessage,
      """|Stock tea broke "the stock is never negative" with Restock(-1):
         |  before: State(0)
         |  after:  State(-1)
         |""".stripMargin
    )
    assertEquals(runtime.state(Gift, "tea"), Gift.State.Blank)
    assertEquals(runtime.state(Stock, "tea"), Stock.State(0))
  }

  test("a transaction sent again with its id isn't applied again and has the same outcome, and another one with this id is refused") {
    val runtime = newBank(balance = 10)
    assertEquals(runtime.send(Transfer(ann, bob, 11), id = "1"), Left(Account.Insufficient(ann, 10)))
    assertEquals(runtime.send(Transfer(ann, bob, 4), id = "2"), Right(6))
    runtime.send(Account(ann, Account.Command.Deposit(100)))
    assertEquals(runtime.send(Transfer(ann, bob, 11), id = "1"), Left(Account.Insufficient(ann, 10)))
    assertEquals(runtime.send(Transfer(ann, bob, 4), id = "2"), Right(6))
    val reuse   = intercept[IdReuse](runtime.send(Transfer(ann, bob, 5), id = "2"))
    assertEquals(reuse, IdReuse("Transfer", "", "2"))
    assertEquals(reuse.getMessage, "The id 2 was already used on Transfer, for another command or with another context.")
    // An id is only that of one transaction or instance.
    assertEquals(runtime.send(Share(1, List(ann)), id = "2"), Right(List(107)))
    assertEquals(runtime.state(Account, bob).balance, 4)
  }

  test("a transaction sent again with its id has the rejection of the state machine that refused it, even if another one has the same states") {
    val runtime = TestRuntime(Model(Approval, Refusal, Settle))
    runtime.send(Approval("a", Approval.Command.Approve))
    runtime.send(Refusal("b", Refusal.Command.Refuse))
    for (_ <- 1 to 2) {
      assertEquals(runtime.send(Settle("a", "c"), id = "1"), Left(Approval.NotAllowed(Phase.Settled, Approval.Command.Approve)))
      assertEquals(runtime.send(Settle("c", "b"), id = "2"), Left(Refusal.NotAllowed(Phase.Settled, Refusal.Command.Refuse)))
      assertEquals(runtime.send(Settle("", "c"), id = "3"), Left(Approval.Error.NoName))
    }
  }

  test("a policy sends transactions, and gets their replies and their rejections") {
    var told    = List.empty[String]
    val runtime = TestRuntime(Paying, new Notices { def tell(to: String, text: String)(using CallKey): Unit = told ::= text })
    runtime.send(Account(Payback.bank, Account.Command.Deposit(10)))
    for (amount <- List(4, 7)) runtime.send(Refund("ann", Refund.Command.Ask(amount)))
    assertEquals(told, List("the bank only has 6", "the bank has 6 left"))
    assertEquals(runtime.state(Account, ann).balance, 4)
  }

  test("a policy that sends the same transaction twice without a key of its own gives up at once") {
    val runtime = TestRuntime(Model(Refund, Account, Share)(Twice))
    runtime.send(Refund("ann", Refund.Command.Ask(1)))
    assertEquals(runtime.state(Account, ann).balance, 2)
    assertEquals(runtime.deadLetters.map(_.attempts), List(1))
    assert(runtime.deadLetters.forall(_.error.contains("Twice sends two commands to Share with the key Twice/")), runtime.deadLetters)
  }

  test("a transaction can't run in a model that doesn't list one of its aggregates, nor a policy in one that doesn't list its transaction") {
    assertNoDiff(
      intercept[IllegalArgumentException](TestRuntime(Model(Refund, Account, Points, Outing)(Twice))).getMessage,
      """|Outing changes Booking. Add Booking to this model.
         |Twice sends commands to Share. Add Share to this model.
         |""".stripMargin
    )
  }

  test("a model draws a transaction with arrows to its aggregates, and from the policies that send it") {
    val lines = Model(Refund, Account, Points, Booking, Outing, Share)(Twice).mermaid.linesIterator.map(_.trim).toList
    assert(lines.contains("Outing[[\"Outing<br><small>transaction</small>\"]]:::transaction"), lines)
    assertEquals(
      lines.filter(_.contains("-->")),
      List("Refund --> Twice", "Outing --> Account", "Outing --> Points", "Outing --> Booking", "Share --> Account", "Twice --> Share")
    )
  }

  test("an exploration checks the aggregates of a model with transactions, and doesn't run these") {
    assertEquals(Model(Account, Transfer).explore(maxStates = 100).size, 1)
  }
}

enum Phase { case Waiting, Settled }

object Approval extends StateMachine[String, Unit] {
  type State = Phase
  enum Error   { case NoName  }
  enum Command { case Approve }

  val machine = states(Phase.Waiting) {
    case Phase.Waiting => {
      case Command.Approve =>
        ensure(id.nonEmpty, Error.NoName)
        Phase.Settled
    }
  }
}

object Refusal extends StateMachine[String, Unit] {
  type State = Phase
  enum Command { case Refuse }

  val machine = states(Phase.Waiting) { case Phase.Waiting => { case Command.Refuse => Phase.Settled } }
}

object Settle extends Transaction(Approval, Refusal) {
  case class Command(approval: String, refusal: String)

  type Error = Approval.NotAllowed | Approval.Error | Refusal.NotAllowed
  type Reply = Unit

  def handle(command: Command) = {
    Refusal(command.refusal).handle(Refusal.Command.Refuse)
    Approval(command.approval).handle(Approval.Command.Approve)
  }
}

private object Twice extends Policy(Share) {
  val on = from(Refund) {
    case (customer, Refund.Event.Asked(amount)) =>
      val share = Share(amount, List(AccountId(customer)))
      send(share)
      send(share)(using key("second"))
      send(share)
  }
}
