package crucible

import scala.annotation.publicInBinary
import scala.language.experimental.safe

import purelogic.{Abort, Reader, StateReader, Writer}

/**
  * A state machine as its macro builds it: its graph, its initial state, its decision, and the names that the graph
  * gives a state and a command. The decision returns the next state, rejects through the Abort, or returns `None` when
  * the state doesn't accept the command.
  */
final class Machine[S, C, E, Ev, Ctx, Id] @publicInBinary private[crucible] (
  val graph: Graph,
  val initial: S,
  private[crucible] val decide: (StateReader[S]^, C, Abort[E]^, Reader[Call[Ctx, Id]]^, Writer[Ev]^, Writer[Deadline[C]]^) -> Option[S],
  private[crucible] val stateName: S -> String,
  private[crucible] val commandName: C -> String
)

/**
  * The cases that a user writes for a [[Machine]], and what they can do.
  */
private[crucible] type Transitions[S, C, E, Ev, Ctx, Id] =
  (StateReader[S], Abort[E], Reader[Call[Ctx, Id]], Writer[Ev], Writer[Deadline[C]]) ?=> PartialFunction[S, PartialFunction[C, S]]
