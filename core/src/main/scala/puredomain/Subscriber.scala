package puredomain

import scala.language.experimental.safe

/**
  * The common parent of [[View]] and [[Policy]], which receive the events of aggregates.
  */
trait Subscriber extends caps.Pure {

  /**
    * The events of one aggregate, and what to do with them.
    */
  type Source <: Subscriber.Source[?]

  /**
    * The events to handle, which `from` gives for one aggregate. `orElse` combines those of several aggregates.
    */
  def on: Subscriber.Sources[Source]
}

object Subscriber {

  /**
    * What a view or a policy handles.
    */
  final class Sources[S] private[puredomain] (private[puredomain] val all: List[S]) {
    infix def orElse(other: Sources[S]): Sources[S] = new Sources(all ++ other.all)
  }

  final private[puredomain] class Source[R](val aggregate: Decider)(val handle: ((aggregate.Id, aggregate.Event)) -> R)

  final private[puredomain] class StateSource[R](val aggregate: StateKeeper)(val handle: ((aggregate.Id, aggregate.State)) -> R)
}
