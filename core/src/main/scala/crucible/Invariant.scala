package crucible

import scala.language.experimental.safe

/**
  * A command that an instance accepted: the state `before` it, the command, the state `after` it, and the context it
  * was sent with. A step invariant matches it, usually with a pattern such as `Step(before, Reserve(_), after, _)`.
  */
final case class Step[+S, +C, +X](before: S, command: C, after: S, context: X)

/**
  * A business rule that an aggregate or a state machine declares in its `invariants`, with its name: a rule about every
  * state, or about every step. It applies to the states or the steps it matches, and is broken where it returns
  * false.
  */
enum Invariant[-S, -C, -X] {
  case OfState(name: String, holds: PartialFunction[S, Boolean])
  case OfStep(name: String, holds: PartialFunction[Step[S, C, X], Boolean])
}
