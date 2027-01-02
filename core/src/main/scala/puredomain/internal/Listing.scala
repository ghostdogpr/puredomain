package puredomain.internal

import scala.annotation.publicInBinary
import scala.language.experimental.safe

import puredomain.{StateKeeper, View}

private[puredomain] type First[K] = K match {
  case (first, second) => first
  case _               => Nothing
}

sealed abstract class Listing {

  def newest(count: Int, after: Option[String] = None): PageRequest[this.type] = new PageRequest(this, isNewestFirst = true, count, after)

  def oldest(count: Int, after: Option[String] = None): PageRequest[this.type] = new PageRequest(this, isNewestFirst = false, count, after)
}

final class ViewListing[+W <: View[?, ?], +A] private[puredomain] (val view: W)(
  private[puredomain] val group: Option[First[view.Key]],
  private[puredomain] val line: (view.Key, view.Value) -> A
) extends Listing

final class StateListing[+G <: StateKeeper, +A] private[puredomain] (val aggregate: G)(
  private[puredomain] val at: Option[StateIndex.Place[?]],
  private[puredomain] val line: (aggregate.Id, aggregate.State) -> A
) extends Listing

final class StateIndex[+G <: StateKeeper, K, +A] private[puredomain] (val aggregate: G)(
  private[puredomain] val version: Int,
  private[puredomain] val keysOf: aggregate.State -> IterableOnce[K],
  line: (aggregate.Id, aggregate.State) -> A
) {

  def apply(key: K): StateListing[G, A] = new StateListing[G, A](aggregate)(Some(new StateIndex.Place(this, key)), line)
}

object StateIndex {
  final class Place[K] private[puredomain] (private[puredomain] val index: StateIndex[?, K, ?], private[puredomain] val key: K)

  final class Declared @publicInBinary private[puredomain] ()
  object Declared {
    inline given declared: Declared = ${ Macros.declared }
  }
}

final class PageRequest[+L <: Listing] private[puredomain] (
  private[puredomain] val listing: L,
  private[puredomain] val isNewestFirst: Boolean,
  private[puredomain] val count: Int,
  private[puredomain] val after: Option[String]
)
