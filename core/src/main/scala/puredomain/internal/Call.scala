package puredomain.internal

import java.time.Instant

import scala.language.experimental.safe

/**
  * The context, the id and the time of the command or query being handled.
  */
class Call[+Ctx, +Id] private[puredomain] (val context: Ctx, val id: Id, val now: Instant)
