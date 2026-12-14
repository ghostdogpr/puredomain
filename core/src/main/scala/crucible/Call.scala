package crucible

import scala.annotation.implicitNotFound
import scala.language.experimental.safe

/**
  * The call being handled: who sent it and which instance it targets. Commands and queries read them with `context`
  * and `id`.
  */
@implicitNotFound(
  "id and context can only be read inside a command, a query, a transition or a rule (a method returning Rule, Read or Decide)."
)
final class Call[+Ctx, +Id] private[crucible] (val context: Ctx, val id: Id) extends caps.SharedCapability
