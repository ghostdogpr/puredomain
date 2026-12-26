package puredomain.internal

import scala.language.experimental.safe

import puredomain.Duration

/**
  * A command that an instance sends to itself once `after` has passed.
  */
final class Deadline[+C] private[puredomain] (val after: Duration, val command: C)
