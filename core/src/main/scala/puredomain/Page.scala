package puredomain

import scala.language.experimental.safe

/**
  * A page of the keys of a view, with their values. `next` is where the next page starts, or None on the last one. Pass
  * it as `after` to read this page, as in `shop.read(Sales.newest(10, after = page.next))`.
  */
final case class Page[+A](values: Vector[A], next: Option[String])
