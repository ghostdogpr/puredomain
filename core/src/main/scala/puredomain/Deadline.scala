package puredomain

import scala.language.experimental.safe

/**
  * A command that an instance sends to itself once `after` has passed.
  */
final class Deadline[+C] private[puredomain] (val after: Duration, val command: C)
