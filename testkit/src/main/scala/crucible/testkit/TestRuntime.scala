package crucible.testkit

import scala.annotation.tailrec
import scala.collection.mutable
import scala.reflect.ClassTag

import crucible.{Decider, Duration, Model, Policy, Query, Request, Step, Subscriber, View}
import crucible.testkit.internal.Explorer

/**
  * Runs a model in memory, for tests. Each command is decided as it is sent, and each instance's state is kept until the
  * runtime is dropped. After each command, the views and the policies of the model handle the events that it emitted,
  * then those that the commands of the policies emitted, until nothing is left. Commands and queries take a context of
  * type `C` and reach the aggregates and state machines `G` that the model lists, and reads and rebuilds reach its views,
  * among `W`.
  * {{{
  * val runtime = TestRuntime(Bank)
  * runtime.send(Account(alice, Deposit(10)))  // Right(10)
  * runtime.query(Account.balance(alice))      // Right(10)
  * runtime.state(Account, alice)              // Account.State(10)
  * }}}
  * The runtime calls the capabilities it is given, usually fakes, when a policy does. Its time is fixed, and only
  * `advance` moves it.
  */
final class TestRuntime[C, G <: Model.Member[C], W <: View[?, ?]] private (
  aggregates: List[Decider],
  subscribers: List[Subscriber],
  capabilities: Seq[Any]
) {
  import TestRuntime.*

  // Aggregates and views are found by reference, since an object may override equals. The states and values found are
  // then their own, but the compiler can't tell.
  private val instances = aggregates.map(aggregate => (aggregate, mutable.HashMap.empty[Any, Instance[?]]))
  private val values    = subscribers.collect { case view: View[?, ?] => (view, mutable.HashMap.empty[Any, Any]) }
  private val policies  = subscribers.collect { case policy: Policy[?] => policy }
  // The events of the event-sourced aggregates that the views have handled, in the order they were emitted.
  private val history   = mutable.ArrayBuffer.empty[Emitted]
  // The events that the views and the policies haven't handled yet, in the order they were emitted.
  private val emitted   = mutable.Queue.empty[Emitted]
  private var settling  = false
  // The milliseconds since the runtime was created, and the commands that are sent when it reaches theirs.
  private var now       = 0L
  private val scheduled = mutable.ArrayBuffer.empty[(at: Long, send: () -> Unit)]

  /**
    * Sends `request` with `context`. A rejection leaves the state unchanged, and a reply keeps the state that the
    * command leaves and has the views and the policies handle the events it emitted, in order. A command that breaks an
    * invariant or a step invariant of its aggregate throws an `AssertionError` that names it.
    */
  def send[E, A](request: Request[G, E, A], context: C): Either[E, A] = settled(decide(request, context))

  /**
    * Sends `request` as above, once: sending it again to the same instance with the same `id` and the same
    * context returns the same rejection or reply, without deciding the command again.
    */
  def send[E, A](request: Request[G, E, A], context: C, id: String): Either[E, A] = {
    val receipts = instance(request.aggregate)(request.id).receipts
    val receipt  = receipts.getOrElseUpdate(id, (request.command, context, decide(request, context)))
    if (receipt.command != request.command || receipt.context != context) {
      throw new AssertionError(
        s"${Explorer.name(request.aggregate)} ${request.id} was sent ${request.command}${by(context)} with the id of ${receipt.command}${by(receipt.context)}. Give each command its own id."
      )
    }
    // The outcome has the types of the request's, since it is the outcome of the same command.
    settled(receipt.outcome.asInstanceOf[Either[E, A]])
  }

  /**
    * Sends `request` as above, in a model whose context is `Unit`.
    */
  def send[E, A](request: Request[G, E, A])(using none: Model.NoContext[C]): Either[E, A] = send(request, none.context)

  /**
    * Moves the time by `duration`. Each scheduled command whose time comes is sent in turn, and its events are handled as
    * those of a command given to `send`.
    */
  def advance(duration: Duration): Unit = {
    val until                 = now + duration.millis
    @tailrec def fire(): Unit = scheduled.filter(_.at <= until).minByOption(_.at) match {
      case Some(next) =>
        scheduled -= next
        now = now.max(next.at)
        settled(next.send())
        fire()
      case None       => now = now.max(until)
    }
    fire()
  }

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
    listed(values, entry.view).get(entry.key).fold(entry.view.initial)(_.asInstanceOf[entry.view.Value])

  /**
    * Folds again every event of the aggregates that `view` folds, from their history, into new values. It fails, naming
    * the aggregate, when one of them keeps no history, because it isn't event-sourced.
    */
  def rebuild(view: W): Either[String, Unit] = {
    val kept = listed(values, view)
    view.on.all.find(!_.aggregate.keepsHistory) match {
      case Some(from) =>
        Left(
          s"${Explorer.name(view)} can't be rebuilt: ${Explorer.name(from.aggregate)} keeps no history, since it isn't event-sourced."
        )
      case None       =>
        kept.clear()
        history.foreach(fold(view, kept, _))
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
  def state(aggregate: G, id: aggregate.Id): aggregate.State = instance(aggregate)(id).state

  private def instance(aggregate: Decider)(id: aggregate.Id): Instance[aggregate.State] =
    listed(instances, aggregate)
      .getOrElseUpdate(id, new Instance[aggregate.State](aggregate.initial))
      .asInstanceOf[Instance[aggregate.State]]

  private def listed[M <: Decider | Subscriber, A](all: List[(M, A)], member: M): A =
    all.collectFirst { case (one, kept) if one eq member => kept }.getOrElse {
      throw new AssertionError(s"${Explorer.name(member)} isn't listed by the model.")
    }

  private def decide[E, A](request: Request[?, E, A], context: request.aggregate.Context): Either[E, A] = {
    import request.{aggregate, command, id}
    val current = instance(aggregate)(id)
    val before  = current.state
    aggregate.run(before, context, id)(request.decide).map { decided =>
      val broken = aggregate.broken(Step(before, command, decided.after, context))
      if (broken.nonEmpty) {
        throw new AssertionError(
          s"""${Explorer.name(aggregate)} $id broke ${Explorer.rules(broken)} with $command${by(context)}:
             |  before: $before
             |  after:  ${decided.after}""".stripMargin
        )
      }
      current.state = decided.after
      decided.events.foreach(event => emitted += new Emitted(aggregate)(id, event))
      decided.deadlines.foreach(d => scheduled += ((now + d.after.millis, () => decide(aggregate.request(id, d.command), context): Unit)))
      decided.reply
    }
  }

  private def by(context: Any): String = Explorer.caller(context).fold("")(c => s" from $c")

  // Has the views and the policies handle the events of `outcome`, and those of the commands that the policies send. When a
  // capability sends a command to the runtime, its events wait for those before them.
  private def settled[A](outcome: A): A = {
    if (!settling) {
      settling = true
      try
        while (emitted.nonEmpty) {
          val next = emitted.dequeue()
          if (next.aggregate.keepsHistory) history += next
          values.foreach((view, kept) => fold(view, kept, next))
          policies.foreach(new Job(_).handle(next))
        }
      finally settling = false
    }
    outcome
  }

  // The first case that matches the event applies, as with a partial function's orElse.
  private def fold[K, V](view: View[K, V], kept: mutable.HashMap[Any, Any], event: Emitted): Unit =
    view.on.all.iterator
      .flatMap(from => event.of(from.aggregate).flatMap(from.changes))
      .nextOption()
      .foreach(_.foreach { (keyed: (K, V -> V)) =>
        val (key, change) = keyed
        kept(key) = change(kept.get(key).fold(view.initial)(_.asInstanceOf[V]))
      })

  final private class Job[Caps](policy: Policy[Caps]) extends Policy.Job {
    // Whether the policy can send now: not while a command that it sent is decided, nor once it has handled the event.
    // Capture checking can't track a policy's send, so a function that a case stores could still call it then.
    private var open = true

    def handle(event: Emitted): Unit =
      try policy.on.all.exists(from => event.of(from.aggregate).exists(from.handle(_)(policy.needs, this))): Unit
      finally open = false

    def send[E, A](request: Request[?, E, A], context: request.aggregate.Context): Either[E, A] = {
      if (!open) throw new AssertionError(s"${Explorer.name(policy)} can only send commands while it handles an event.")
      if (!aggregates.exists(_ eq request.aggregate)) {
        val to = Explorer.name(request.aggregate)
        throw new AssertionError(s"${Explorer.name(policy)} sends commands to $to. Add $to to this model.")
      }
      open = false
      val outcome = decide(request, context)
      open = true
      outcome
    }

    def capability[A](tag: ClassTag[A]): A =
      find(capabilities, tag).getOrElse(throw new AssertionError(needs(policy, tag)))
  }
}

object TestRuntime {

  /**
    * A runtime for `model`, in which no instance has accepted a command yet, and whose policies call `capabilities`, each
    * found by the trait it extends. It fails, naming each, when a policy needs a capability that isn't given, or when a
    * view or a policy handles the events of an aggregate that the model doesn't list, since no command could reach that
    * aggregate.
    */
  def apply[C, G <: Model.Member[C], W <: Subscriber](model: Model[C, G, W], capabilities: Any*): TestRuntime[C, G, W & View[?, ?]] = {
    val sources  = for {
      subscriber <- model.subscribers
      from       <- subscriber.on.all
      if !model.aggregates.exists(_ eq from.aggregate)
    } yield s"${Explorer.name(subscriber)} reads events from ${Explorer.name(from.aggregate)}. Add ${Explorer.name(from.aggregate)} to this model."
    val missing  = for {
      case policy: Policy[?] <- model.subscribers
      tag <- policy.needs.tags
      if find(capabilities, tag).isEmpty
    } yield needs(policy, tag)
    val problems = sources ++ missing
    if (problems.nonEmpty) throw new AssertionError(problems.distinct.mkString("\n"))
    new TestRuntime(model.aggregates, model.subscribers, capabilities)
  }

  private def find[A](capabilities: Seq[Any], tag: ClassTag[A]): Option[A] = capabilities.collectFirst { case tag(found) => found }

  private def needs(policy: Policy[?], tag: ClassTag[?]): String = s"${Explorer.name(policy)} needs ${Explorer.name(tag.runtimeClass)}."

  final private class Instance[S](var state: S) {
    val receipts = mutable.HashMap.empty[String, (command: Any, context: Any, outcome: Either[Any, Any])]
  }

  /**
    * An event that an instance emitted.
    */
  final private class Emitted(val aggregate: Decider)(id: aggregate.Id, event: aggregate.Event) {
    // The id and the event, if they are those of `other`.
    def of(other: Decider): Option[(other.Id, other.Event)] =
      Option.when(other eq aggregate)((id.asInstanceOf[other.Id], event.asInstanceOf[other.Event]))
  }
}
