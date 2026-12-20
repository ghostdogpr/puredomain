package crucible

import scala.annotation.publicInBinary
import scala.language.experimental.safe

import purelogic.{Abort, Reader, StateReader, Writer}

/**
  * The declaration of a [[StateMachine]], which `states` builds.
  */
final class Machine[S, C, E, Ev, Ctx, Id] @publicInBinary private[crucible] (
  val graph: Graph,
  val initial: S,
  private[crucible] val decide: (StateReader[S]^, C, Abort[E]^, Reader[Call[Ctx, Id]]^, Writer[Ev]^, Writer[Deadline[C]]^) -> Option[S],
  private[crucible] val stateName: S -> String,
  private[crucible] val commandName: C -> String
)

private[crucible] type Transitions[S, C, E, Ev, Ctx, Id] =
  (StateReader[S], Abort[E], Reader[Call[Ctx, Id]], Writer[Ev], Writer[Deadline[C]]) ?=> PartialFunction[S, PartialFunction[C, S]]
