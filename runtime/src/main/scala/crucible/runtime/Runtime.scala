package crucible.runtime

import scala.annotation.unused

export purelogic.Abort

import crucible.{Decider, Model, Query, Request, Subscriber, View}
import crucible.runtime.internal.Engine

/**
  * The runtime of the model `M`, as in `Runtime[Shop.type]`:
  * {{{
  * import crucible.runtime.*
  *
  * def serve(shop: Runtime[Shop.type]): Unit = {
  *   val status: Either[NotYourOrder | CheckedOut | EmptyOrder | IdReuse, Order.Status] = Abort {
  *     shop.send(Order(order, CheckOut), customer, id = requestId)
  *     shop.query(Order.status(order), customer)
  *   }
  * }
  * }}}
  * Its methods block the calling thread until the store answers, so call them from virtual threads on the JVM. They throw a
  * [[RuntimeFailure]] when the store fails. Those that take the types of the model are extensions, which find these types from `M`.
  */
final class Runtime[M <: Model[?, ?]] private[crucible] (private val engine: Engine.ForModel[M]) extends AutoCloseable {

  /**
    * Stops folding events, firing deadlines and running policies. Other runtimes that share the store, or the next one, take
    * over.
    */
  def close(): Unit = engine.close()

  /**
    * The events that the policies failed to handle, by any runtime that shares the store.
    */
  def deadLetters: List[DeadLetter] = engine.deadLetters

  /**
    * Queues the event of `letter` again for its policy, with a new budget of retries and the same keys. It returns `false`
    * if the letter was replayed or dropped already, or if the policy doesn't read the events of its aggregate any more, and doesn't
    * wait for the policy.
    */
  def replay(letter: DeadLetter): Boolean = engine.replay(letter)

  /**
    * Removes `letter`, and returns `false` if it was replayed or dropped already.
    */
  def drop(letter: DeadLetter): Boolean = engine.drop(letter)
}

object Runtime {

  /**
    * Runs `model` on `store`, until it is closed. Its policies call `capabilities`, each found by the trait it extends, the first one if
    * several do:
    * {{{
    * Using.resource(Runtime(Shop, store, BankPayments(bank)))(shop => serve(shop))
    * }}}
    * Several runtimes, on one node or on many, can run the same model on the same store. The [[Json]] codec of each type of the
    * model is derived with jsoniter-scala, unless a `JsonValueCodec` is given here, and a type that has neither is a compile
    * error.
    * It fails, naming each problem, when the model can't run with them, and with a [[StoreFailure]] when the store fails. A view
    * that is new, or whose version was raised, is filled from the history of the event-sourced aggregates that it reads. During a
    * rolling deploy, what the older nodes save can reach it an hour later, and never if it comes from the other aggregates.
    */
  def apply[G <: Decider, W <: Subscriber](model: Model[G, W], store: Store, capabilities: Any*)(
    using formats: Formats[G, W]
  ): Runtime[model.type] = new Runtime[model.type](new Engine(model, store, formats, capabilities).start())

  extension [G <: Decider, W <: Subscriber](runtime: Runtime[? <: Model[G, W]]) {

    /**
      * Sends `request` with `context` and returns its reply, or rejects through the `Abort` in scope. Commands that are sent to
      * one instance at the same time, from any runtime, are each decided on the state that the ones before leave.
      */
    def send[D <: Decider, E, A, C](request: Request[D, E, A], context: C)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, C],
      covers: Covers[E]
    ): A =
      covers(runtime.engine.send(request, reads.context(context)))

    /**
      * Sends `request` as above, once: sending it again to the same instance with the same `id` and the same context has
      * the same outcome, without applying it again. With another command or another context, it is rejected with an [[IdReuse]].
      */
    def send[D <: Decider, E, A, C](request: Request[D, E, A], context: C, id: String)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, C],
      covers: Covers[E | IdReuse]
    ): A =
      covers(runtime.engine.send(request, reads.context(context), id))

    /**
      * Sends `request` to an aggregate or a state machine that reads no context.
      */
    def send[D <: Decider, E, A](request: Request[D, E, A])(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, Unit],
      covers: Covers[E]
    ): A =
      runtime.send(request, ())

    /**
      * Sends `request` once with the id `id`, to an aggregate or a state machine that reads no context.
      */
    def send[D <: Decider { type Context = Unit }, E, A](request: Request[D, E, A], id: String)(
      using @unused listed: Model.Lists[G, D],
      covers: Covers[E | IdReuse]
    ): A =
      runtime.send(request, (), id)

    /**
      * Asks `query` with `context` and returns its reply, or rejects through the `Abort` in scope. It reads the stored state,
      * so it sees every command sent before, by any runtime.
      */
    def query[D <: Decider, E, A, C](query: Query[D, E, A], context: C)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[query.aggregate.Context, C],
      covers: Covers[E]
    ): A =
      covers(runtime.engine.query(query, reads.context(context)))

    /**
      * Asks `query` as above, to an aggregate or a state machine that reads no context.
      */
    def query[D <: Decider, E, A](query: Query[D, E, A])(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[query.aggregate.Context, Unit],
      covers: Covers[E]
    ): A =
      runtime.query(query, ())

    /**
      * The value of a key of a view, as in `read(Sales(tea))`. The events are folded in the background, so it may not show the
      * last commands yet. It throws a [[RebuildInProgress]] until a view that was added to the model, or whose version was raised, is filled.
      */
    def read[V <: View[?, ?]](entry: View.Entry[V])(using @unused listed: Model.Lists[W, V]): entry.view.Value = runtime.engine.read(entry)
  }
}
