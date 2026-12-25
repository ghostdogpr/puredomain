package fixtures

import puredomain.*

// Spending deliberately doesn't check the balance, so that it can become negative.
object Gift extends StateMachine[String, Unit] {
  enum State {
    case Blank
    case Loaded(balance: Int)
    case Spent
  }

  enum Error {
    case InvalidAmount(amount: Int)
  }

  enum Command {
    case Load(amount: Int)
    case Spend(amount: Int)
  }

  import Command.*
  import Error.*
  import State.*

  val machine = states(Blank) {
    case Blank           => {
      case Load(amount) =>
        ensure(amount > 0, InvalidAmount(amount))
        Loaded(amount)
    }
    case Loaded(balance) => {
      case Spend(amount) =>
        ensure(amount > 0, InvalidAmount(amount))
        if (amount == balance) Spent else Loaded(balance - amount)
    }
  }

  override val invariants = List(
    onState("a loaded card has a positive balance") { case Loaded(balance) => balance > 0 }
  )
}

val Wallet = Model(Stock, Gift)
