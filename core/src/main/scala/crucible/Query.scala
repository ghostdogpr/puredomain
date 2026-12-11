package crucible

/**
  * A read of one instance that can't change it, refused with a rejection of type `E` or replying `A`. An aggregate's
  * queries are one enum whose cases each declare their rejections, a union or `Nothing`, and their reply:
  * {{{
  * enum Query[+E, +A] extends crucible.Query[E, A] {
  *   case CanWithdraw(amount: Int) extends Query[Closed, Boolean]
  * }
  * }}}
  */
@caps.assumeSafe
trait Query[+E, +A]
