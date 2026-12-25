package puredomain.testkit

/**
  * What deciding a command would do. If the command is rejected, `after` is the same as `before` and there are no
  * events.
  */
final case class Inspection[+S, +E, +A, +Ev](before: S, result: Either[E, A], after: S, events: Vector[Ev])
