package crucible

import java.time.Instant

import scala.language.experimental.safe

/**
  * The call being handled, which commands and queries read with `context`, `id` and `now`.
  */
class Call[+Ctx, +Id] private[crucible] (val context: Ctx, val id: Id, val now: Instant)
