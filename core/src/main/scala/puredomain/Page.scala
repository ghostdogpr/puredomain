package puredomain

import scala.language.experimental.safe

/**
  * One page of view entries. Pass `next` as `after` to request the following page. The last page has `next = None`.
  */
final case class Page[+A](values: Vector[A], next: Option[String])
