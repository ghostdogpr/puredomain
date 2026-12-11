package crucible

/**
  * A request for a change to one instance, refused with a rejection of type `E` or replying `A`. An aggregate's
  * commands are one enum whose cases each declare their rejections, a union or `Nothing`, and their reply:
  * {{{
  * enum Command[+E, +A] extends crucible.Command[E, A] {
  *   case Withdraw(amount: Int) extends Command[Insufficient | Closed, Int]
  * }
  * }}}
  */
@caps.assumeSafe
trait Command[+E, +A]
