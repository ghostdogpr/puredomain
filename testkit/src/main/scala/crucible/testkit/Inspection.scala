package crucible.testkit

/**
  * What deciding a command would do: the instance's state `before` it, its rejection or reply, and the state `after` it,
  * which is `before` when the command is rejected.
  */
final case class Inspection[+S, +E, +A](before: S, result: Either[E, A], after: S)
