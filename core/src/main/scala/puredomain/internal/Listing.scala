package puredomain.internal

import scala.language.experimental.safe

import puredomain.View

// The first part of a key that is a pair. Any other key has none.
private[puredomain] type First[K] = K match {
  case (first, second) => first
  case _               => Nothing
}

final class Listing[+W <: View[?, ?], +A] private[puredomain] (val view: W)(
  private[puredomain] val group: Option[First[view.Key]],
  private[puredomain] val line: (view.Key, view.Value) -> A
) {

  /**
    * The first `count` keys with their values, from the newest one. For the next page, pass the `next` of this one as
    * `after`.
    */
  def newest(count: Int, after: Option[String] = None): PageRequest[W, A] = new PageRequest(this, isNewestFirst = true, count, after)

  /**
    * The same as `newest`, from the oldest key.
    */
  def oldest(count: Int, after: Option[String] = None): PageRequest[W, A] = new PageRequest(this, isNewestFirst = false, count, after)
}

final class PageRequest[+W <: View[?, ?], +A] private[puredomain] (
  private[puredomain] val listing: Listing[W, A],
  private[puredomain] val isNewestFirst: Boolean,
  private[puredomain] val count: Int,
  private[puredomain] val after: Option[String]
)
