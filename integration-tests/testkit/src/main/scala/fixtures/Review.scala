package fixtures

import puredomain.*

final case class Reviewer(name: String)

object Review extends StateMachine[Int, Reviewer] {
  enum State {
    case Draft
    case `In review`(by: String)
    case `On hold: legal`
    case Published
  }

  enum Command {
    case Submit(reviewer: String)
    case Hold
    case Publish
  }

  import Command.*
  import State.*

  val machine = states(Draft) {
    case Draft            => {
      case Submit(reviewer) if reviewer.nonEmpty && reviewer.length < 20 => `In review`(reviewer)
      case Submit(_)                                                     => `In review`(context.name)
    }
    case `In review`(_)   => {
      case Hold    => `On hold: legal`
      case Publish => Published
    }
    case `On hold: legal` => { case Publish => Published }
  }
}
