package crucible.testkit

import scala.collection.mutable

import crucible.{Decider, Model, Query, Request, Step, View}
import crucible.testkit.internal.Explorer

/**
  * Runs a model in memory, for tests. Each command is decided as it is sent, and each instance's state is kept until the
  * runtime is dropped. The views of the model fold the events of each accepted command right after it. Commands and
  * queries take a context of type `C` and reach the aggregates and state machines `G` that the model lists, and reads
  * and rebuilds reach its views `W`.
  * {{{
  * val runtime = TestRuntime(Bank)
  * runtime.send(Account(alice, Deposit(10)))  // Right(10)
  * runtime.query(Account.balance(alice))      // Right(10)
  * runtime.state(Account, alice)              // Account.State(10)
  * }}}
  */
final class TestRuntime[C, G <: Model.Member[C], W <: View[?, ?]] private (views: List[W]) {
  // Aggregates and views are found by reference, since an object may override equals. The states and values found are
  // then their own, but the compiler can't tell.
  private var states  = List.empty[(Decider, mutable.HashMap[Any, Any])]
  private val values  = views.map(view => (view, mutable.HashMap.empty[Any, Any]))
  // The events of the event-sourced aggregates, in the order they were emitted.
  private val history = mutable.ArrayBuffer.empty[(source: Decider, id: Any, event: Any)]

  /**
    * Sends `request` with `context`. A rejection leaves the state unchanged, and a reply keeps the state that the
    * command leaves and has the views fold the events it emitted, in order. A command that breaks an invariant or a step
    * invariant of the aggregate throws an `AssertionError` that names it.
    */
  def send[E, A](request: Request[G, E, A], context: C): Either[E, A] = {
    val before = state(request.aggregate, request.id)
    request.aggregate.run(before, context, request.id)(request.decide).map { decided =>
      val broken = request.aggregate.broken(Step(before, request.command, decided.after, context))
      if (broken.nonEmpty) {
        val by = Explorer.caller(context).fold("")(c => s" from $c")
        throw new AssertionError(
          s"""${Explorer.name(request.aggregate)} ${request.id} broke ${Explorer.rules(broken)} with ${request.command}$by:
             |  before: $before
             |  after:  ${decided.after}""".stripMargin
        )
      }
      statesOf(request.aggregate)(request.id) = decided.after
      decided.events.foreach { event =>
        if (request.aggregate.keepsHistory) history += ((request.aggregate, request.id, event))
        values.foreach((view, kept) => fold(view, kept, request.aggregate, request.id, event))
      }
      decided.reply
    }
  }

  /**
    * Sends `request` as above, in a model whose context is `Unit`.
    */
  def send[E, A](request: Request[G, E, A])(using none: Model.NoContext[C]): Either[E, A] = send(request, none.context)

  /**
    * Asks `query` with `context`, returning its rejection or its reply.
    */
  def query[E, A](query: Query[G, E, A], context: C): Either[E, A] =
    query.aggregate.answer(state(query.aggregate, query.id), context, query.id)(query.read)

  /**
    * Asks `query` as above, in a model whose context is `Unit`.
    */
  def query[E, A](query: Query[G, E, A])(using none: Model.NoContext[C]): Either[E, A] = this.query(query, none.context)

  /**
    * The value of a key of a view, as in `read(Sales(tea))`. It is the view's initial value until an event changes it.
    */
  def read(entry: View.Entry[W]): entry.view.Value =
    valuesOf(entry.view).get(entry.key).fold(entry.view.initial)(_.asInstanceOf[entry.view.Value])

  /**
    * Folds again every event of the aggregates that `view` folds, from their history, into new values. It fails, naming
    * the aggregate, when one of them keeps no history, because it isn't event-sourced.
    */
  def rebuild(view: W): Either[String, Unit] = {
    val kept = valuesOf(view)
    view.on.sources.find(!_.source.keepsHistory) match {
      case Some(from) =>
        Left(s"${Explorer.name(view)} can't be rebuilt: ${Explorer.name(from.source)} keeps no history, since it isn't event-sourced.")
      case None       =>
        kept.clear()
        history.foreach(h => fold(view, kept, h.source, h.id, h.event))
        Right(())
    }
  }

  /**
    * Decides `request` with `context` as `send` does, without checking the invariants or keeping the state it leaves:
    * the state before, the rejection or the reply, the state after and the events emitted. The runtime is unchanged.
    */
  def inspect[S, Ev, E, A](request: Request[G { type State = S; type Event = Ev }, E, A], context: C): Inspection[S, E, A, Ev] = {
    val before = state(request.aggregate, request.id)
    request.aggregate
      .run(before, context, request.id)(request.decide)
      .fold(
        rejection => Inspection(before, Left(rejection), before, Vector.empty),
        d => Inspection(before, Right(d.reply), d.after, d.events)
      )
  }

  /**
    * Inspects `request` as above, in a model whose context is `Unit`.
    */
  def inspect[S, Ev, E, A](request: Request[G { type State = S; type Event = Ev }, E, A])(
    using none: Model.NoContext[C]
  ): Inspection[S, E, A, Ev] =
    inspect(request, none.context)

  /**
    * The current state of the instance of `aggregate` whose id is `id`. It is the aggregate's initial state until the
    * instance accepts a command.
    */
  def state(aggregate: G, id: aggregate.Id): aggregate.State =
    statesOf(aggregate).get(id).fold(aggregate.initial)(_.asInstanceOf[aggregate.State])

  private def statesOf(aggregate: Decider): mutable.HashMap[Any, Any] =
    states.collectFirst { case (listed, instances) if listed eq aggregate => instances }.getOrElse {
      val instances = mutable.HashMap.empty[Any, Any]
      states = (aggregate, instances) :: states
      instances
    }

  private def valuesOf(view: View[?, ?]): mutable.HashMap[Any, Any] =
    values.collectFirst { case (listed, kept) if listed eq view => kept }.getOrElse {
      throw new AssertionError(s"${Explorer.name(view)} isn't listed by the model.")
    }

  // The id and the event are those of `source`, which the view's folds of `source` take. The first fold that matches
  // the event applies, as with a partial function's orElse.
  private def fold[K, V](view: View[K, V], kept: mutable.HashMap[Any, Any], source: Decider, id: Any, event: Any): Unit =
    view.on.sources.iterator
      .filter(_.source eq source)
      .flatMap(from => from.changes(id.asInstanceOf[from.source.Id], event.asInstanceOf[from.source.Event]))
      .nextOption()
      .foreach(_.foreach { (keyed: (K, V -> V)) =>
        val (key, change) = keyed
        kept(key) = change(kept.get(key).fold(view.initial)(_.asInstanceOf[V]))
      })
}

object TestRuntime {

  /**
    * A runtime for `model`, in which no instance has accepted a command yet. It fails, naming each, when a view reads the
    * events of an aggregate that the model doesn't list, since no command could reach that aggregate.
    */
  def apply[C, G <: Model.Member[C], W <: View[?, ?]](model: Model[C, G, W]): TestRuntime[C, G, W] = {
    val missing = for {
      view <- model.views
      from <- view.on.sources
      if !model.aggregates.exists(_ eq from.source)
    } yield s"${Explorer.name(view)} reads events from ${Explorer.name(from.source)}. Add ${Explorer.name(from.source)} to this model."
    if (missing.nonEmpty) throw new AssertionError(missing.distinct.mkString("\n"))
    new TestRuntime(model.views)
  }
}
