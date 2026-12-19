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
  background: Background,
  leases: Leases,
  lease: FiniteDuration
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

  private val tasks: Map[Store.Key, Task]     = (instances.flatMap(_.tasks) ++ jobs.map(_.task)).map(task => task.key -> task).toMap
  // Those that a step does itself.
  private val stepTasks: Map[Store.Key, Task] = tasks.filterNot(_._2.runsApart)

  private def take(tasks: Map[Store.Key, Task]): Option[(Store.Claim, Task)] =
    store.take(tasks.keySet, lease).flatMap(claim => tasks.get(claim.key).map((claim, _)))

  /**
    * Does the background work of the model until `close`, and calls `prepare` on the thread of each policy's handling, before it.
    */
  def start(prepare: () -> Unit = () => ()): this.type = {
    background.start(() => step(prepare))
    this
  }

  /**
    * Does on this thread what one task has to do now, if there is any. What fails reaches the caller, except the failure of a
    * policy that its retries handle.
    */
  def runNext(): Unit = take(tasks) match {
    case Some((claim, task)) => task.run(store, claim)
    case None                => ()
  }

  /**
    * Does what one task has to do now, or starts it if it runs apart, and returns how long to wait before the next step.
    */
  private def step(prepare: () -> Unit): FiniteDuration =
    attempt {
      // First, so that this runtime doesn't take what it still runs.
      take(if (leases.renew() && background.claims.size < MostApart) tasks else stepTasks) match {
        case Some((claim, task)) =>
          // The store may have swallowed the interruption of `close`.
          background.proceed()
          // A task that fails waits for its lease to end, and must not delay the others.
          def run(): Unit =
            attempt(task.run(store, claim))(
              background.log(s"${task.describe(claim.partition.id)} failed. It is tried again in $lease.", _)
            )
          if (task.runsApart)
            background.startApart(claim) { () =>
              prepare()
              run()
            }
          else run()
          Duration.Zero
        case None                => Poll
      }
    } { error =>
      background.log(s"Looking for the work of views, deadlines and policies failed. It is tried again in $Pause.", error)
      Pause
    }

  // Anything that `work` throws is a failure, even a fatal error, which would end the background work without a trace.
  private def attempt[A](work: => A)(recover: Throwable => A): A =
    try work
    catch { case error: Throwable => recover(error) }
}

private[crucible] object Engine {

  /**
    * The engine of the model `M`, whose context is all that its type tells.
    */
  type ForModel[M <: Model[?, ?, ?]] = M match {
    case Model[c, g, w] => Engine[c]
  }

  // How long a runtime has a task that it takes, unless it renews its lease. A task that fails, or whose runtime stops, is taken
  // again after it.
  private val Lease     = 30.seconds
  // How many tasks run apart at once. The others wait, but not those of the steps.
  private val MostApart = 16
  // How long a runtime waits when it takes nothing, and when it can't reach the store.
  private val Poll      = 100.millis
  private val Pause     = 1.second

  /**
    * Opens the engine of `model`, whose deadlines follow `clock`, in milliseconds. The engine of a test checks the invariants after
    * each command that is accepted, and lets an `AssertionError` in the handling of a policy reach the caller of `runNext`. It
    * fails, naming each problem, when the model can't run.
    */
  def open[C, G <: Model.Member[C], W <: Subscriber](
    model: Model[C, G, W],
    store: Store,
    formats: Formats[C, G, W],
    capabilities: Seq[Any],
    clock: () -> Long = () => System.currentTimeMillis(),
    lease: FiniteDuration = Lease,
    isTest: Boolean = false
  ): Engine[C] = {
    val policies   = Members.bind(model, capabilities).fold(problems => throw new IllegalArgumentException(problems.mkString("\n")), identity)
    val background = new Background
    val leases     = new Leases(store, background, lease)
    val values     = model.subscribers.collect {
      case view: View[?, ?] => new ViewValues(entryOf(formats.views)(_.view, view), store, background, leases)
    }
    val reads      = policies.flatMap(bound => Model.distinctMembers(bound.policy.on.all.map(_.aggregate)).map((bound, _)))

    // Its type parameters name the types of the member.
    def openInstances[X, I, S, Ev, Cmd](one: Formats.Aggregate[C, X, I, S, Ev, Cmd]): Instances[C, ?] = {
      val views    = values.filter(_.view.on.all.exists(_.aggregate eq one.aggregate))
      val handling = reads.collect { case (bound, aggregate) if aggregate eq one.aggregate => Jobs.taskName(Members.name(bound.policy), one.name) }
      new Instances[C, one.aggregate.type](one.aggregate)(store, one, views, handling, clock, isTest)
    }

    val instances = model.aggregates.map(aggregate => openInstances(entryOf(formats.aggregates)(_.aggregate, aggregate)))
    val letters   = new DeadLetters(store, policies.map(bound => Members.name(bound.policy)))
    val jobs      = reads.map { (bound, aggregate) =>
      new Jobs[C](bound, entryOf(formats.aggregates)(_.aggregate, aggregate), instances, letters, background, isTest)
    }
    new Engine[C](store, instances, values, jobs, letters, background, leases, lease)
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
