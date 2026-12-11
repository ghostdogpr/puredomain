package crucible

/**
  * The call being handled: who sent it and which instance it targets. A command or query reads them with `context` and
  * `id`.
  */
@caps.assumeSafe
final class Call[+Ctx, +Id] private[crucible] (val context: Ctx, val id: Id) extends caps.SharedCapability
