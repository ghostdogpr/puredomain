package crucible.runtime

import scala.quoted.*

/**
  * Shows that an `Abort` in scope covers the rejections `E` of a command or a query. Its own type, instead of an `Abort[E]`,
  * lets the compiler say what to do when there is none.
  */
final class Covers[E] private (abort: Abort[E]) extends caps.SharedCapability {
  private[runtime] def apply[A](outcome: Either[E, A]): A = abort.extractEither(outcome)
}

object Covers extends Uncovered {
  given covered: [E] => (abort: Abort[E]) => Covers[E] = new Covers(abort)
}

/**
  * The error when no `Abort` covers the rejections, with a lower priority than the evidence that one does.
  */
sealed trait Uncovered {
  inline given uncovered: [E] => Covers[E] = ${ Uncovered.report[E] }
}

object Uncovered {
  def report[E: Type](using Quotes): Expr[Covers[E]] = {
    import quotes.reflect.*
    val rejections = TypeRepr.of[E].dealias.show(using Printer.TypeReprShortCode)
    quotes.reflect.report.errorAndAbort(s"This can be rejected with $rejections. Call it in an Abort that covers them, as in Abort { ... }.")
  }
}
