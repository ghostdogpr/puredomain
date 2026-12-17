package crucible

import scala.language.experimental.safe

/**
  * A command that an instance scheduled to itself with `schedule`, and how long `after` a runtime sends it.
  */
final class Deadline[+C] private[crucible] (val after: Duration, val command: C)
