package crucible

import scala.language.experimental.safe

/**
  * A command that an instance accepted, with the events that it emitted and the states before and after it.
  */
final private[crucible] class Step[S, C, E, X, I](val before: S, val command: C, val events: Vector[E], val after: S, call: Call[X, I])
  extends Call[X, I](call.context, call.id, call.now)

/**
  * An invariant that an aggregate or a state machine declares. It `holds` for the initial state or for a step.
  */
final private[crucible] class Invariant[S, T](val name: String, val holds: Either[S, T] -> Boolean)
