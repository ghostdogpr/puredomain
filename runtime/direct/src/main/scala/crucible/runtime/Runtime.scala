package crucible.runtime

export purelogic.Abort

import crucible.{Model, Query, Request, Subscriber, View}
import crucible.runtime.internal.Engine

/**
  * The runtime of the model `M`, as in `Runtime[Shop.type]`:
  * {{{
  * import crucible.runtime.*
  *
  * def serve(shop: Runtime[Shop.type]): Unit = {
  *   val status: Either[NotYourOrder | CheckedOut | EmptyOrder, Order.Status] = Abort {
  *     shop.send(Order(order, CheckOut), customer, id = requestId)
  *     shop.query(Order.status(order), customer)
  *   }
  * }
  * }}}
  * Its methods block the calling thread, so call them from virtual threads. They throw a [[RuntimeFailure]] when the store
  * fails. Those that take the types of the model are extensions, which find these types from `M`.
  */
final class Runtime[M <: Model[?, ?, ?]] private (private val engine: Engine.ForModel[M]) extends AutoCloseable {

  /**
    * Stops folding events and firing deadlines. Other runtimes that share the store, or the next one, take over.
    */
  def close(): Unit = engine.close.lower
}

object Runtime extends SendOnce {

  /**
    * Runs `model` on `store`, until it is closed:
    * {{{
    * Using.resource(Runtime(Shop, store))(shop => serve(shop))
    * }}}
    * Several runtimes, on one node or on many, can run the same model on the same store. The store must be able to keep every
    * type of the model, or this is a compile error. During a rolling deploy, a change to what a view reads only counts for
    * the commands handled after every older node has stopped.
    */
  def apply[C, G <: Model.Member[C], W <: Subscriber](model: Model[C, G, W], store: Store)(
    using formats: Formats[C, G, W, store.Stored, store.Format]
  ): Runtime[model.type] = new Runtime[model.type](Engine.open(model, store, formats).lower)

  extension [C, G <: Model.Member[C], W <: Subscriber](runtime: Runtime[? <: Model[C, G, W]]) {

    /**
      * Sends `request` with `context` and returns its reply, or rejects through the `Abort` in scope. Commands that are sent to
      * one instance at the same time, from any runtime, are each decided on the state that the ones before leave.
      */
    def send[E, A](request: Request[G, E, A], context: C)(using covers: Covers[E]): A = covers(runtime.engine.send(request, context, None).lower)

    /**
      * Sends `request` as above, once: sending it again to the same instance with the same `id` and the same context has
      * the same outcome, without applying it again. With another command or another context, it throws an [[IdReuse]].
      */
    def send[E, A](request: Request[G, E, A], context: C, id: String)(using covers: Covers[E]): A =
      covers(runtime.engine.send(request, context, Some(id)).lower)

    /**
      * Sends `request` as above, in a model whose context is `Unit`.
      */
    def send[E, A](request: Request[G, E, A])(using none: Model.NoContext[C], covers: Covers[E]): A = runtime.send(request, none.context)

    /**
      * Asks `query` with `context` and returns its reply, or rejects through the `Abort` in scope. It reads the stored state,
      * so it sees every command sent before, by any runtime.
      */
    def query[E, A](query: Query[G, E, A], context: C)(using covers: Covers[E]): A = covers(runtime.engine.query(query, context).lower)

    /**
      * Asks `query` as above, in a model whose context is `Unit`.
      */
    def query[E, A](query: Query[G, E, A])(using none: Model.NoContext[C], covers: Covers[E]): A = runtime.query(query, none.context)

    /**
      * The value of a key of a view, as in `read(Sales(tea))`. The events are folded in the background, so it may not show the
      * last commands yet.
      */
    def read(entry: View.Entry[W & View[?, ?]]): entry.view.Value = runtime.engine.read(entry).lower
  }
}

/**
  * The methods that have a lower priority than those of [[Runtime]]: in a model whose context is a `String`,
  * `send(request, "ann")` sends with a context.
  */
sealed trait SendOnce {
  extension [G <: Model.Member[Unit], W <: Subscriber](runtime: Runtime[? <: Model[Unit, G, W]]) {

    /**
      * Sends `request` once with the id `id`, in a model whose context is `Unit`.
      */
    def send[E, A](request: Request[G, E, A], id: String)(using Covers[E]): A = Runtime.send(runtime)(request, (), id)
  }
}
