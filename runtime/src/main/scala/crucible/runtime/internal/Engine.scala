package crucible.runtime.internal

import scala.concurrent.duration.*

import crucible.{Decider, Model, Query, Request, Subscriber, View}
import crucible.internal.Members
import crucible.runtime.{Formats, Store}

/**
  * Runs a model on a store: it decides commands, answers queries and reads views for callers. It folds events, fires
  * deadlines and runs the jobs of policies in the background, until it is closed, or only when `runNext` is called in a test.
  */
final private[crucible] class Engine[C] private (
  store: Store,
  instances: List[Instances[C, ?]],
  values: List[ViewValues[?, ?]],
  jobs: List[Jobs[C]],
  letters: DeadLetters,
  background: Background
) {
  import Engine.*

  def send[E, A](request: Request[?, E, A], context: C, id: Option[String]): Either[E, A] = {
    val target = instancesOf(request.aggregate)
    target.send(request.id, request.command, target.contextOf(context), id)(request.decide)
  }

  def query[E, A](query: Query[?, E, A], context: C): Either[E, A] = {
    val target = instancesOf(query.aggregate)
    query.aggregate.answer(target.state(query.id), target.contextOf(context), query.id)(query.read)
  }

  def instancesOf(aggregate: Decider): Instances[C, aggregate.type] = Engine.instancesOf(instances, aggregate)

  // The values are those of the view found, but the compiler can't tell.
  def read(entry: View.Entry[View[?, ?]]): entry.view.Value =
    entryOf(values)(_.view, entry.view).asInstanceOf[ViewValues[entry.view.Key, entry.view.Value]].read(entry.key)

  export letters.{all as deadLetters, drop, replay}

  /**
    * Stops the background work. What it was doing is left in the store, where any runtime can take it.
    */
  def close(): Unit = background.close()

  private val work: Map[String, Work] = (instances.flatMap(_.work) ++ jobs.map(_.work)).map(one => one.queue -> one).toMap
  private val queues                  = work.keys.toList

  private def take(): Option[(Store.Claim, Work)] = store.take(queues, Lease, Most).flatMap(taken => work.get(taken.queue).map((taken, _)))

  /**
    * Does on this thread the work of one line that is ready, if there is any. What fails reaches the caller, except the
    * failure of a policy that its retries handle.
    */
  def runNext(): Unit = take() match {
    case Some((taken, one)) => one.handle(taken)
    case None               => ()
  }

  /**
    * Does the work of one line, and returns how long to wait before the next step.
    */
  private def step(prepare: () -> Unit): FiniteDuration =
    attempt {
      take() match {
        // Work that fails waits for its lease to end, and must not delay the others.
        case Some((taken, one)) =>
          // The store may have swallowed the interruption of `close`.
          background.proceed()
          def handle(): Unit =
            attempt(one.handle(taken))(background.log(s"${one.describe(taken.partition.id)} failed. It is tried again in $Lease.", _))
          if (one.apart) background.apart { () => prepare(); handle() } else handle()
          Duration.Zero
        case None               => Poll
      }
    } { error =>
      background.log("The store can't be reached for views, deadlines and policies.", error)
      Pause
    }

  // Anything that `work` throws is a failure, even a fatal error, which would end the background work without a trace.
  private def attempt[A](work: => A)(failed: Throwable => A): A =
    try work
    catch { case error: Throwable => failed(error) }
}

private[crucible] object Engine {

  /**
    * The engine of the model `M`, whose context is all that its type tells.
    */
  type ForModel[M <: Model[?, ?, ?]] = M match {
    case Model[c, g, w] => Engine[c]
  }

  // How long a runtime holds the work it takes. Work that fails, or whose runtime stops, is taken again after it.
  private val Lease = 30.seconds
  // Of how many commands a runtime folds the events at once, within the time of a lease.
  private val Most  = 100
  // How long a runtime waits when it takes nothing, and when it can't reach the store.
  private val Poll  = 100.millis
  private val Pause = 1.second

  /**
    * Opens the engine of `model`, which calls `prepare` on the thread of each policy's handling, before it. The engine of a
    * test has no background, checks the invariants after each command that is accepted, and lets an `AssertionError` in the
    * handling of a policy reach the caller of `runNext`. It fails, naming each problem, when the model can't run.
    */
  def open[C, G <: Model.Member[C], W <: Subscriber](
    model: Model[C, G, W],
    store: Store,
    formats: Formats[C, G, W],
    capabilities: Seq[Any],
    prepare: () -> Unit = () => (),
    isTest: Boolean = false
  ): Engine[C] = {
    val policies   = Members.bind(model, capabilities).fold(problems => throw new IllegalArgumentException(problems.mkString("\n")), identity)
    val background = new Background
    val values     = model.subscribers.collect { case view: View[?, ?] => new ViewValues(entryOf(formats.views)(_.view, view), store, background) }
    val reads      = policies.flatMap(bound => Model.distinctMembers(bound.policy.on.all.map(_.aggregate)).map((bound, _)))

    // Its type parameters name the types of the member.
    def openInstances[X, I, S, Ev, Cmd](one: Formats.Aggregate[C, X, I, S, Ev, Cmd]): Instances[C, ?] = {
      val folding = values.filter(_.view.on.all.exists(_.aggregate eq one.aggregate))
      val queues  = reads.collect { case (bound, aggregate) if aggregate eq one.aggregate => Jobs.queue(Members.name(bound.policy), one.name) }
      new Instances[C, one.aggregate.type](one.aggregate)(store, one, folding, queues, isTest)
    }

    val instances = model.aggregates.map(aggregate => openInstances(entryOf(formats.aggregates)(_.aggregate, aggregate)))
    val letters   = new DeadLetters(store, policies.map(bound => Members.name(bound.policy)))
    val jobs      = reads.map { (bound, aggregate) =>
      new Jobs[C](bound, entryOf(formats.aggregates)(_.aggregate, aggregate), store, instances, letters, background, isTest)
    }
    val engine    = new Engine[C](store, instances, values, jobs, letters, background)
    if (!isTest) background.start(() => engine.step(prepare))
    engine
  }

  // The instances are those of the aggregate found, but the compiler can't tell.
  def instancesOf[C](all: List[Instances[C, ?]], aggregate: Decider): Instances[C, aggregate.type] =
    entryOf(all)(_.aggregate, aggregate).asInstanceOf[Instances[C, aggregate.type]]

  // Members are found by reference, since an object may override equals.
  private def entryOf[A](all: List[A])(member: A => AnyRef, wanted: Decider | Subscriber): A =
    all.find(one => member(one) eq wanted).getOrElse {
      throw new IllegalArgumentException(s"${Members.name(wanted)} isn't listed by the model.")
    }
}
