package crucible

import scala.language.experimental.safe

/**
  * A [[View]] or a [[Policy]], which a model lists after its aggregates and to which a runtime gives their events.
  */
trait Subscriber extends caps.Pure {

  /**
    * The events of one aggregate that it handles.
    */
  type Source <: Subscriber.Source[?]

  /**
    * The events that it handles, from each aggregate, combined with `orElse`.
    */
  def on: Subscriber.Sources[Source]
}

object Subscriber {

  /**
    * The events that a view or a policy handles. Combine those of several aggregates with `orElse`.
    */
  final class Sources[S <: Source[?]] private[crucible] (private[crucible] val all: List[S]) {
    infix def orElse(other: Sources[S]): Sources[S] = new Sources(all ++ other.all)
  }

  /**
    * The events of one aggregate that a view or a policy handles. `handle` gives what it does for one, with the id of its instance.
    */
  final private[crucible] class Source[R](val aggregate: Decider)(val handle: ((aggregate.Id, aggregate.Event)) -> R)
}
