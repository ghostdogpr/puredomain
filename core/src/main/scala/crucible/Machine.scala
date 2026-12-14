package crucible

import scala.annotation.publicInBinary
import scala.language.experimental.safe

import purelogic.{Abort, StateReader}

/**
  * A state machine as its macro builds it: its graph, its initial state and its decision. The decision returns the next
  * state, rejects through the Abort, or returns `None` when the state doesn't accept the command.
  */
final class Machine[S, C, E, Ctx, Id] @publicInBinary private[crucible] (
  val graph: Graph,
  val initial: S,
  private[crucible] val decide: (StateReader[S]^, C, Abort[E]^, Call[Ctx, Id]^) -> Option[S]
)
