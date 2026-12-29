package puredomain.internal

import java.time.Instant

import scala.language.experimental.safe

class Call[+Ctx, +Id] private[puredomain] (val context: Ctx, val id: Id, val now: Instant)
