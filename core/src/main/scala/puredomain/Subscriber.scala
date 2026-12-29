package puredomain

import scala.language.experimental.safe

import puredomain.internal.StoredMember

/**
  * The common parent of [[View]] and [[Policy]], which receive the events of aggregates.
  */
trait Subscriber extends StoredMember {

  /**
    * A source pairs an aggregate with a handler for its events.
    */
  type Source <: Subscriber.Source[?]

  /**
    * Use `from` to handle events from one aggregate and `orElse` to combine handlers. Only the first matching case
    * runs.
    */
  def on: Subscriber.Sources[Source]
}

object Subscriber {

  /**
    * Combines event or state handlers in the order they are tried.
    */
  final class Sources[S] private[puredomain] (private[puredomain] val all: List[S]) {
    infix def orElse(other: Sources[S]): Sources[S] = new Sources(all ++ other.all)
  }

  final private[puredomain] class Source[R](val aggregate: Decider)(val handle: ((aggregate.Id, aggregate.Event)) -> R)

  final private[puredomain] class StateSource[R](val aggregate: StateKeeper)(val handle: ((aggregate.Id, aggregate.State)) -> R)
}
