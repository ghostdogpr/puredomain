package fixtures

import purelogic.*

import crucible.{Model, StateMachine}

/**
  * A gift card that is loaded once and spent until nothing is left. Spending deliberately doesn't check the balance, so
  * that a card can be left with a negative balance.
  */
object Gift extends StateMachine[String, Any] {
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
    invariant("a loaded card has a positive balance") { case Loaded(balance) => balance > 0 }
  )
}

val Wallet = Model[Unit](Stock, Gift)
