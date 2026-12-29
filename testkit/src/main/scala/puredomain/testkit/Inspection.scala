package puredomain.testkit

/**
  * Shows the effects of a command without saving them. On rejection, `after` equals `before` and `events` is empty.
  */
final case class Inspection[+S, +E, +A, +Ev](before: S, result: Either[E, A], after: S, events: Vector[Ev])
