package fixtures

import puredomain.*

// Rules that are inline, so that the graph shows the rejections in their bodies.
object Door extends StateMachine[String, Unit] {
  enum State {
    case Open, Closed
  }

  enum Error {
    case Locked, Blocked
    case TooFast(speed: Int)
  }

  enum Command {
    case Close
    case Swing(speed: Int)
    case Lean(speed: Int)
    case Knock
  }

  import Command.*
  import Error.*

  val machine = states(State.Open) {
    case State.Open => {
      case Close        =>
        mustHaveKey
        if (purelogic.Abort[Error, Unit](must(id.nonEmpty, Blocked)).isRight) State.Closed else state
      case Swing(speed) =>
        List(speed, speed + 1).foreach(mustBeSlow(_))
        State.Closed
      case Lean(speed)  => if (force(speed) > 1) State.Closed else state
      case Knock        =>
        mustBeFree
        State.Closed
    }
  }

  private inline def mustHaveKey: Rule[Error] = must(id.nonEmpty, Locked)

  private inline def must(condition: Boolean, error: Error): Rule[Error] = ensure(condition, error)

  private inline def mustBeSlow(speed: Int): Rule[Error] = {
    must(speed != 5, Blocked)
    ensure(speed < 9, TooFast(speed))
  }

  private inline def force(speed: Int): Read[Error, Int] = Option(speed).filter(_ < 9).orFail(TooFast(speed))

  // The body of a rule that isn't inline is unknown, so the graph shows every case of its type.
  private inline def mustBeFree: Rule[Error] = isFree
  private def isFree: Rule[Error]            = ensure(id.nonEmpty, Blocked)
}
