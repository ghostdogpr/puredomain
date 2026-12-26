package puredomain.internal

import scala.annotation.publicInBinary
import scala.language.experimental.safe

import purelogic.{Abort, Reader, StateReader, Writer}

import puredomain.Graph

/**
  * The declaration of a [[puredomain.StateMachine]], which `states` builds.
  */
final class Machine[S, C, E, Ev, Ctx, Id] @publicInBinary private[puredomain] (
  val graph: Graph,
  val initial: S,
  private[puredomain] val decide: (StateReader[S]^, C, Abort[E]^, Reader[Call[Ctx, Id]]^, Writer[Ev]^, Writer[Deadline[C]]^) -> Option[S],
  private[puredomain] val stateName: S -> String,
  private[puredomain] val commandName: C -> String
)

private[puredomain] type Transitions[S, C, E, Ev, Ctx, Id] =
  (StateReader[S], Abort[E], Reader[Call[Ctx, Id]], Writer[Ev], Writer[Deadline[C]]) ?=> PartialFunction[S, PartialFunction[C, S]]
