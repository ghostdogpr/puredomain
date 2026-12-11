package crucible

import scala.annotation.publicInBinary
import scala.language.implicitConversions

/**
  * One domain: the aggregates it holds. Each user project declares its model as an object, which a runtime runs:
  * {{{
  * object Bank extends Model {
  *   def aggregates = List(Account)
  * }
  * }}}
  * Each command and query comes with a context, such as who sends it, which the caller gives to the runtime. A model
  * declares its context's type, and the aggregates that read the context declare the same type or a supertype:
  * {{{
  * object Shop extends Model {
  *   type Context = Customer
  *   def aggregates = List(Order)
  * }
  * }}}
  * A model that doesn't declare it has the context `()`, and its runtime takes commands and queries without one.
  * Listing an aggregate that reads contexts of another type fails to compile.
  */
@caps.assumeSafe
trait Model {

  /**
    * The type of the context of each command and query.
    */
  type Context

  def aggregates: List[Model.Entry[Context]]
}

@caps.assumeSafe
object Model {

  /**
    * An aggregate as a model whose context is of type `C` lists it.
    */
  @caps.assumeSafe
  final class Entry[C] @publicInBinary private[crucible] (private[crucible] val aggregate: Aggregate)

  @caps.assumeSafe
  object Entry {

    /**
      * Lets a model list an aggregate object as it is.
      */
    implicit inline def apply[C](aggregate: Aggregate): Entry[C] = ${ Contexts.entry[aggregate.type, C]('aggregate) }
  }

  /**
    * Shows that a model doesn't declare its context, or declares a type of which `()` is a value, so that a runtime
    * takes commands and queries without one and gives them `context`, which is `()`.
    */
  @caps.assumeSafe
  final class NoContext[C] @publicInBinary private[crucible] (private[crucible] val context: C)

  @caps.assumeSafe
  object NoContext {
    inline given [C]: NoContext[C] = ${ Contexts.none[C] }
  }
}
