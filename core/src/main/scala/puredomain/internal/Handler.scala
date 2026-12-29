package puredomain.internal

import scala.language.experimental.safe

trait Handler extends StoredMember {
  type Id
  type Context
  type AnyCommand

  // How a command is decided. This is a class for each kind of handler, since the compiler can't give contexts to a
  // function whose type is abstract here.
  private[puredomain] type RequestDecision[+E, +A]
}
