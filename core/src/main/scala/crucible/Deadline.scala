package crucible

import scala.language.experimental.safe

/**
  * A command that an instance sends to itself once `after` has passed.
  */
final class Deadline[+C] private[crucible] (val after: Duration, val command: C)
