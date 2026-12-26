package fixtures

import puredomain.*

final case class SameAccount(account: AccountId)

object Transfer extends Transaction(Account) {
  import Account.Command.*

  case class Command(from: AccountId, to: AccountId, amount: Int)

  type Error = SameAccount | Account.Insufficient | Account.Closed.type
  type Reply = Int

  def handle(command: Command) = command match {
    case Command(from, to, amount) =>
      ensure(from != to, SameAccount(from))
      val (payer, payee) = (Account(from), Account(to))
      // The payee changes first, so that a rejection of the payer undoes it.
      payee.handle(Deposit(amount))
      payer.handle(Withdraw(amount))
  }
}

// Deposits the same amount in each account, and returns the balances.
object Share extends Transaction(Account) {
  case class Command(amount: Int, accounts: List[AccountId])

  type Error = Account.Closed.type
  type Reply = List[Int]

  def handle(command: Command) = command.accounts.map(Account(_).handle(Account.Command.Deposit(command.amount)))
}

object Total extends Transaction(Account) {
  case class Command(accounts: List[AccountId])

  type Error = Nothing
  type Reply = Int

  def handle(command: Command) = command.accounts.map(Account(_).state.balance).sum
}

val Banking = Model(Account, Transfer, Share, Total)

// Pays each refund from the account of the bank, and tells the customer.
object Payback extends Policy(Transfer, Notices) {
  val bank = AccountId("bank")

  val on = from(Refund) {
    case (refund, Refund.Event.Asked(amount)) =>
      send(Transfer(bank, AccountId(refund), amount)) match {
        case Right(left)                         => Notices.tell(refund, s"the bank has $left left")
        case Left(Account.Insufficient(_, left)) => Notices.tell(refund, s"the bank only has $left")
        case Left(rejection)                     => Notices.tell(refund, s"not paid: $rejection")
      }
  }
}

val Paying = Model(Refund, Account, Transfer)(Payback)

// Pays half of the balance, then spends as many points as what is left. It requests the seat first, so that a rejection
// of the others undoes it.
object Outing extends Transaction(Booking, Account, Points) {
  case class Command(booking: String, customer: String, seat: Int)

  type Error = Booking.NotAllowed | Account.Insufficient | Account.Closed.type | Points.NotEnough
  type Reply = Int

  def handle(command: Command) = {
    val account = Account(AccountId(command.customer))
    Booking(command.booking).handle(Booking.Command.Request(command.seat))
    val left    = account.handle(Account.Command.Withdraw(account.state.balance / 2))
    Points(command.customer).handle(Points.Command.Spend(left))
  }
}

val Outings = Model(Account, Booking, Points, Referral, Card, Outing)(Activity)

object Publishing extends Transaction(Document, Reminder) {
  case class Command(document: String, editor: Editor)

  type Error = Document.NotAdmin | Document.Locked.type | Reminder.AlreadyStarted.type
  type Reply = List[String]

  def handle(command: Command) = {
    val document = Document(command.document)
    document.ensure(Document.mustBeAdmin, command.editor)
    document.handle(Document.Command.Edit, command.editor)
    Reminder(command.document).handle(Reminder.Command.Start(1.day), command.editor.name)
    document.handle(Document.Command.Edit, Editor("robot", admin = false))
  }
}

val Press = Model(Document, Reminder, Publishing)(Reminded)

// The stock breaks its rule, even if it is right at the end.
object Bundle extends Transaction(Gift, Stock) {
  case class Command(name: String)

  type Error = Gift.NotAllowed | Gift.Error
  type Reply = Int

  def handle(command: Command) = {
    Gift(command.name).handle(Gift.Command.Load(5))
    Stock(command.name).handle(Stock.Command.Restock(-1))
    Stock(command.name).handle(Stock.Command.Restock(1))
  }
}

val Bundles = Model(Stock, Gift, Bundle)
