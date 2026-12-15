package crucible.testkit

/**
  * What deciding a command would do: the instance's state `before` it, its rejection or reply, the state `after` it,
  * which is `before` when the command is rejected, and the `events` it emits, in order, none when it is rejected.
  */
final case class Inspection[+S, +E, +A, +Ev](before: S, result: Either[E, A], after: S, events: Vector[Ev])
