package puredomain.runtime

import scala.annotation.unused
import scala.concurrent.duration.FiniteDuration

export purelogic.Abort

import puredomain.{Decider, Model, Page, Query, Request, Subscriber, View}
import puredomain.internal.{Handler, PageRequest}
import puredomain.runtime.internal.Engine

/**
  * The runtime of the model `M`, as in `Runtime[Shop.type]`:
  * {{{
  * import puredomain.runtime.*
  *
  * def serve(shop: Runtime[Shop.type]): Unit = {
  *   val status: Either[NotYourOrder | CheckedOut | EmptyOrder, Order.Status] = Abort {
  *     shop.send(Order(order, CheckOut), customer, id = requestId)
  *     shop.query(Order.status(order), customer)
  *   }
  * }
  * }}}
  * Its methods block the calling thread until the store answers, so call them from virtual threads. They throw a
  * [[RuntimeFailure]] when they can't do their work, such as when the store fails.
  */
final class Runtime[M <: Model[?, ?]] private[puredomain] (private val engine: Engine.ForModel[M]) extends AutoCloseable {

  /**
    * Stops the background work. The other runtimes that share the store continue it, or else the next one does.
    */
  def close(): Unit = engine.close()

  /**
    * The events that the policies of this model gave up on, in any runtime that shares the store.
    */
  def deadLetters: List[DeadLetter] = engine.deadLetters

  /**
    * Gives the event of `letter` to its policy again, with all its retries and the same keys, and doesn't wait for the
    * policy. It returns `false` if the letter was already replayed or dropped, or if the policy doesn't read the events
    * of the letter's aggregate any more.
    */
  def replay(letter: DeadLetter): Boolean = engine.replay(letter)

  /**
    * Removes `letter`. It returns `false` if the letter was already replayed or dropped.
    */
  def drop(letter: DeadLetter): Boolean = engine.drop(letter)
}

object Runtime {

  /**
    * Runs `model` on `store` until it is closed. A policy that needs a capability gets the first of `capabilities` that
    * implements it:
    * {{{
    * Using.resource(Runtime(Shop, store, BankPayments(bank)))(shop => serve(shop))
    * }}}
    * Several runtimes, on one node or on many, can share a store. The [[Json]] codec of each type of the model is
    * derived, unless a `JsonValueCodec` is given here.
    *
    * It throws an exception that names each problem when the model can't run, such as when a capability is missing or
    * when a new view needs a `fill`, and a [[StoreFailure]] when the store fails.
    *
    * A view that is new, or whose version was raised, is filled from the history of the event-sourced aggregates that
    * it reads, and from the states of the others with its `fill`. It can miss what older nodes save during a deploy
    * until it goes through the instances a second time, an hour later. It doesn't look for it after that, so stop the
    * older nodes within an hour.
    */
  def apply[G <: Handler, W <: Subscriber](model: Model[G, W], store: Store, capabilities: Any*)(
    using formats: Formats[G, W]
  ): Runtime[model.type] = apply(model, store, Settings(), capabilities*)

  /**
    * The same as the other `apply`, with other settings than the default ones:
    * {{{
    * Runtime(Shop, store, Settings(keepOutcomes = 30.days), BankPayments(bank))
    * }}}
    */
  def apply[G <: Handler, W <: Subscriber](model: Model[G, W], store: Store, settings: Settings, capabilities: Any*)(
    using formats: Formats[G, W]
  ): Runtime[model.type] =
    new Runtime[model.type](new Engine(model, store, formats, capabilities, keepOutcomes = settings.outcomes).start())

  extension [G <: Handler, W <: Subscriber](runtime: Runtime[? <: Model[G, W]]) {

    /**
      * Sends `request` with `context`, and returns its reply or rejects through the `Abort` in scope. Commands that are
      * sent to one instance at the same time, by any runtime, have the same effect as if they were sent one after the
      * other.
      */
    def send[D <: Handler, E, A, C](request: Request[D, E, A], context: C)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, C],
      covers: Covers[E]
    ): A =
      covers(runtime.engine.send(request, reads.context(context)))

    /**
      * Sends `request` once. If it is sent again to the same instance with the same `id` and the same context, it isn't
      * applied again and has the same outcome. If the `id` was used for another command or with another context, it
      * throws an [[IdReuse]]. The `id` is new again once the outcome is removed, as [[Settings]] says.
      */
    def send[D <: Handler, E, A, C](request: Request[D, E, A], context: C, id: String)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, C],
      covers: Covers[E]
    ): A =
      covers(runtime.engine.send(request, reads.context(context), id))

    /**
      * Sends `request` to an aggregate that reads no context.
      */
    def send[D <: Handler, E, A](request: Request[D, E, A])(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[request.aggregate.Context, Unit],
      covers: Covers[E]
    ): A =
      runtime.send(request, ())

    /**
      * Sends `request` once, to an aggregate that reads no context.
      */
    def send[D <: Handler { type Context = Unit }, E, A](request: Request[D, E, A], id: String)(
      using @unused listed: Model.Lists[G, D],
      covers: Covers[E]
    ): A =
      runtime.send(request, (), id)

    /**
      * Asks `query` with `context`, and returns its reply or rejects through the `Abort` in scope. It sees every
      * command that has already returned, in any runtime that shares the store.
      */
    def query[D <: Decider, E, A, C](query: Query[D, E, A], context: C)(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[query.aggregate.Context, C],
      covers: Covers[E]
    ): A =
      covers(runtime.engine.query(query, reads.context(context)))

    /**
      * Asks `query` to an aggregate that reads no context.
      */
    def query[D <: Decider, E, A](query: Query[D, E, A])(
      using @unused listed: Model.Lists[G, D],
      reads: Model.Reads[query.aggregate.Context, Unit],
      covers: Covers[E]
    ): A =
      runtime.query(query, ())

    /**
      * The value of a key of a view, as in `read(Sales(tea))`. Views are updated in the background, so it may not show
      * the last commands yet. It throws a [[RebuildInProgress]] while a view that is new, or whose version was raised,
      * is being filled.
      */
    def read[V <: View[?, ?]](entry: View.Entry[V])(using @unused listed: Model.Lists[W, V]): entry.view.Value = runtime.engine.read(entry)

    /**
      * A page of the keys of a view, as in `read(Sales.newest(10))`. The keys can change from one page to the next. It
      * throws a [[RebuildInProgress]] as for a single key.
      */
    def read[V <: View[?, ?], A](page: PageRequest[V, A])(using @unused listed: Model.Lists[W, V]): Page[A] = runtime.engine.read(page)

    /**
      * How late a view, a policy or an aggregate is, or 0 if it is up to date: the age of the oldest event that the view
      * or the policy hasn't finished, or how late the oldest scheduled command of the aggregate is. It covers all the
      * runtimes that share the store.
      */
    def lag[P <: Decider | Subscriber](part: P)(using @unused listed: Model.Lists[G | W, P]): FiniteDuration = runtime.engine.lag(part)

    /**
      * Deletes the instance `id` of `aggregate` with the work that it still has, and returns once its data is gone. It
      * then starts from `initial` again. The views first handle its last events, and keep their values. If this
      * throws, call it again.
      */
    def delete[D <: Decider](aggregate: D, id: aggregate.Id)(using @unused listed: Model.Lists[G, D]): Unit =
      runtime.engine.instancesOf(aggregate).delete(id)
  }
}
