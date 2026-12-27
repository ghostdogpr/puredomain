package puredomain.compile

import Snippets.{bank, exactly, lineOf, payment, transfer, Error}

class TransactionsSpec extends CompileSuite {

  // `line` doesn't compile in the transaction.
  private def assertRefused(line: String, message: String, header: String = "Account, Order, Door")(using munit.Location): Unit = {
    val code = bank(s"$line\n      BigInt(0)", header)
    assertErrors(code, Error(lineOf(code, line), message))
  }

  test("a transaction needs no type for `handle`, and is sent with the fields of its command") {
    val alice = "AccountId(\"a\")"
    for (fields <- List(s"$alice, $alice, 4", s"from = $alice, to = $alice, amount = 4"))
      assertCompiles(bank(transfer) + exactly(s"Transfer($fields)", "Request[Transfer.type, SameAccount | InvalidAmount | Insufficient, BigInt]"))
  }

  test("a transaction reads the state of an instance, gives it a context and checks its rules, also in a method that `handle` uses") {
    assertCompiles(bank(transfer, others = payment) + exactly("Pay(\"o1\")", "Request[Pay.type, Closed | Door.NotAllowed, Order.State]"))
  }

  test("a transaction can only use the aggregates that its header names") {
    for (header <- List("Account, Door", ""))
      assertRefused(
        "Order(\"o1\").state: Unit",
        "This is an instance, which can only be used inside a transaction whose header names its aggregate.",
        header
      )
  }

  test("a rejection that the Error of a transaction doesn't list is refused, wherever it comes from") {
    def message(rejection: String) =
      s"This rejects with $rejection, so add it to the Error of this transaction, or to the type of the method that calls this."
    assertRefused("ensure(amount > 0, Closed())", message("Closed"))
    assertRefused("fail(Door.Stuck)", message("Door.Stuck"))
    assertRefused("Account(from).handle(Close)", message("Closed"))
    assertRefused("Account(from).ensure(Account.isOpen)", message("Closed"))
    assertRefused("Door(\"d1\").handle(Door.Command.Push)", message("Door.NotAllowed"))
  }

  test("an instance gets the context that its aggregate reads") {
    assertRefused(
      "Order(\"o1\").handle(Order.Command.Pay)",
      "The aggregate or state machine reads a Customer as its context, so send this with one."
    )
    assertRefused(
      "Account(from).handle(Deposit(1), Customer(\"ann\")): Unit",
      "The aggregate or state machine reads no context, so send this without one."
    )
  }

  test("an instance only has its state, `handle` and `ensure`") {
    for (change <- List("update(_.deposit(1))", "set(Account.State(0))", "emit(1)", "schedule(1.day)(Close)"))
      assertFails(bank(s"Account(from).$change"), s"value ${change.takeWhile(_ != '(')} is not a member of snippet.Account.OpenInstance")
  }

  test("an instance only exists inside a transaction") {
    val outside = bank(transfer, others = "def alice = Account(AccountId(\"a\"))")
    assertErrors(
      outside,
      Error(
        lineOf(outside, "def alice"),
        "This is an instance, which can only be used inside a transaction whose header names its aggregate."
      )
    )
    val later   = bank(
      "BigInt(0)",
      others = """object Late extends Transaction(Account) {
                 |  case class Command(account: AccountId)
                 |  type Error = Nothing
                 |  type Reply = () => BigInt
                 |  def handle(command: Command) = () => Account(command.account).state.balance
                 |}""".stripMargin
    )
    assertFails(later, "is not included in the allowed capture set {any}\nof an enclosing function literal with expected type () -> BigInt.")
  }

  test("a transaction is sent with all the fields of its command, in order") {
    for (fields <- List("AccountId(\"a\"), 4", "to = AccountId(\"a\"), from = AccountId(\"b\"), amount = 4"))
      assertFails(
        bank(transfer, others = s"val transfer = Transfer($fields)"),
        "Required: (from : snippet.AccountId, to : snippet.AccountId, amount : Int)"
      )
  }

  test("the command of a transaction is a case class with fields") {
    for (command <- List("case class Command()", "type Command = Int")) {
      val code = bank("BigInt(0)", command = command, others = "val transfer = Transfer(4)").replace("case Command(from, to, amount)", "case _")
      assertFails(code, "The Command of a transaction must be a case class with at least one field.")
    }
  }

  test("a policy only sends the transactions that its header names, and a runtime only those of its model") {
    val send    = "send(Transfer(id, id, 1))"
    val policy  = bank(transfer, others = s"object Reward extends Policy(Account) {\n  val on = from(Account) { case (id, _) => $send }\n}")
    assertErrors(
      policy,
      Error(lineOf(policy, send), "This policy sends a command to Transfer, so name it in its header, as in Policy(Transfer).")
    )
    val runtime = bank(transfer, others = "val Small = Model(Account)") +
      Snippets.application("def pay(bank: Runtime[Small.type], id: AccountId) = Abort(bank.send(Transfer(id, id, 1)))")
    assertApplicationErrors(runtime, Error(lineOf(runtime, "def pay"), "Transfer isn't listed by the model of this runtime. Add it to the model."))
  }

  test("a transaction has no lag") {
    val code = bank(transfer) + Snippets.application("def lag(bank: Runtime[Bank.type]) = bank.lag(Transfer)")
    assertApplicationErrors(
      code,
      Error(lineOf(code, "def lag"), "Found:    snippet.Transfer.type\nRequired: puredomain.Decider | puredomain.Subscriber")
    )
  }

  test("a runtime needs a Json of the command, the rejections and the reply of a transaction") {
    val code = bank(transfer).replace("type Reply = BigInt", "type Reply = Any") + Snippets.application("def run = Runtime(Bank, Store.inMemory())")
    assertApplicationErrors(
      code,
      Error(
        lineOf(code, "def run"),
        "This model can't be stored:\n- the reply of Transfer, Any: Only sealed traits or abstract classes are supported as an ADT base. " +
          "Please consider sealing the 'scala.Any' or provide a custom implicitly accessible codec for it."
      )
    )
  }

  test("two state machines whose states only differ by a type argument, and with the same commands, can't share a transaction") {
    def machine(name: String, value: String) =
      s"""object $name extends StateMachine[String, Unit] {
         |  type State   = Phase[$value]
         |  type Command = Action
         |  val machine = states(Phase.Waiting()) { case Phase.Waiting() => { case Action.Finish => Phase.Done() } }
         |}
         |""".stripMargin
    val code                                 =
      s"""package snippet
         |
         |import puredomain.*
         |
         |enum Phase[A] {
         |  case Waiting()
         |  case Done()
         |}
         |enum Action { case Finish }
         |${machine("First", "Int")}
         |${machine("Second", "String")}
         |object Both extends Transaction(First, Second) {
         |  case class Command(id: String)
         |  type Error = First.NotAllowed | Second.NotAllowed
         |  type Reply = Unit
         |  def handle(command: Command) = {
         |    First(command.id).handle(Action.Finish)
         |    Second(command.id).handle(Action.Finish)
         |  }
         |}
         |val Two = Model(First, Second, Both)
         |""".stripMargin + Snippets.application("def run = Runtime(Two, Store.inMemory())")
    assertApplicationErrors(
      code,
      Error(
        lineOf(code, "def run"),
        "This model can't be stored:\n" +
          "- a rejection of Both, First.NotAllowed: it can't be told apart from Second.NotAllowed when it is stored.\n" +
          "- a rejection of Both, Second.NotAllowed: it can't be told apart from First.NotAllowed when it is stored."
      )
    )
  }
}
