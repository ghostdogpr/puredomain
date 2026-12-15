package crucible

import scala.language.experimental.safe

/**
  * The call being handled: who sent it and which instance it targets. Commands and queries read them with `context`
  * and `id`.
  */
final class Call[+Ctx, +Id] private[crucible] (val context: Ctx, val id: Id)
