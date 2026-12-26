package puredomain

import scala.language.experimental.safe

import puredomain.internal.Call

final private[puredomain] class Step[S, C, E, X, I](val before: S, val command: C, val events: Vector[E], val after: S, call: Call[X, I])
  extends Call[X, I](call.context, call.id, call.now)

// `holds` takes the initial state or a step.
final private[puredomain] class Invariant[S, T](val name: String, val isOnState: Boolean, val holds: Either[S, T] -> Boolean)
