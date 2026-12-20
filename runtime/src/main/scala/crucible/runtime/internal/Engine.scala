package crucible.runtime.internal

import scala.concurrent.duration.*

import crucible.{Decider, Model, Query, Request, Subscriber, View}
import crucible.internal.Members
import crucible.runtime.{DeadLetter, Formats, IdReuse, Store}

/**
  * Runs a model on a store: it decides commands, answers queries and reads views for callers. It folds events, fires
  * deadlines and runs the jobs of policies in the background, until it is closed, or only when `runNext` is called in a test.
  *
  * The time is that of `clock`, in milliseconds. The engine of a test checks the invariants after each command that is accepted, and
  * lets an `AssertionError` in the handling of a policy reach the caller of `runNext`. Creating one fails, naming each problem, when
  * the model can't run.
  */
final private[crucible] class Engine[G <: Decider, W <: Subscriber](
  model: Model[G, W],
  store: Store,
  formats: Formats[G, W],
  capabilities: Seq[Any],
  clock: () -> Long = () => System.currentTimeMillis(),
  lease: FiniteDuration = Engine.Lease,
  isTest: Boolean = false
) {
  import Engine.*

  private val policies   =
    Members
      .bind(model, capabilities)(policy => entryOf(formats.policies)(_.policy, policy).name)
      .fold(problems => throw new IllegalArgumentException(problems.mkString("\n")), identity)
  private val background = new Background
  private val leases     = new Leases(store, background, lease)
  private val letters    = new DeadLetters(store, policies.map(_.name))
  private val values     = model.subscribers.collect {
    case view: View[?, ?] => new ViewValues(entryOf(formats.views)(_.view, view), store, leases)
  }
  private val instances  = model.aggregates.map(aggregate => openInstances(entryOf(formats.aggregates)(_.aggregate, aggregate)))

  // Its type parameters name the types of the member.
  private def openInstances[C, I, S, Ev, Cmd](one: Formats.Aggregate[C, I, S, Ev, Cmd]): Instances[?] = {
    def reads(subscriber: Subscriber) = subscriber.on.all.exists(_.aggregate eq one.aggregate)
    val folds                         = values.filter(value => reads(value.view)).map(value => new value.Reader(one))
    val jobs                          = policies.filter(bound => reads(bound.policy)).map(new Jobs(_, one, this, letters, background, isTest).task)
    new Instances[one.aggregate.type](one.aggregate)(store, one, folds, jobs, clock, isTest)
  }

  private val tasks: Map[Store.Key, Task]     = (instances.flatMap(_.tasks) ++ values.flatMap(_.passes)).map(task => task.key -> task).toMap
  // Those that a step does itself.
  private val stepTasks: Map[Store.Key, Task] = tasks.filterNot(_._2.runsApart)

  def send[E, A](request: Request[?, E, A], context: request.aggregate.Context): Either[E, A] = send(request, context, None)

  def send[E, A](request: Request[?, E, A], context: request.aggregate.Context, id: String): Either[E | IdReuse, A] =
    send(request, context, Some(CommandId(id, identity)))

  private def send[E, A](request: Request[?, E, A], context: request.aggregate.Context, as: Option[CommandId[E]]): Either[E, A] =
    instancesOf(request.aggregate).send(request, context, as)

  def query[E, A](query: Query[?, E, A], context: query.aggregate.Context): Either[E, A] = {
    val instances = instancesOf(query.aggregate)
    query.aggregate.answer(instances.state(query.id), instances.callOf(context, query.id))(query.read)
  }

  // The instances are those of the aggregate found, but the compiler can't tell.
  def instancesOf(aggregate: Decider): Instances[aggregate.type] =
    entryOf(instances)(_.aggregate, aggregate).asInstanceOf[Instances[aggregate.type]]

  // The values are those of the view found, but the compiler can't tell.
  def read(entry: View.Entry[View[?, ?]]): entry.view.Value =
    entryOf(values)(_.view, entry.view).asInstanceOf[ViewValues[entry.view.Key, entry.view.Value]].read(entry.key)

  export letters.{all as deadLetters, drop}

  /**
    * Gives the event of `letter` to its policy again, and returns whether the letter was there and the policy still reads its aggregate.
    */
  def replay(letter: DeadLetter): Boolean =
    tasks.get(Records.letterId.decode(letter.id).task).exists(letters.replay(letter, _))

  /**
    * Stops the background work. What it was doing is left in the store, where any runtime can take it.
    */
  def close(): Unit = background.close()

  private def take(tasks: Map[Store.Key, Task]): Option[(Store.Claim, Task)] =
    store.take(tasks.keySet, lease).flatMap(claim => tasks.get(claim.key).map((claim, _)))

  /**
    * Does the background work of the model until `close`, and calls `prepare` on the thread of each policy's handling and each rebuild, before it.
    */
  def start(prepare: () -> Unit = () => ()): this.type = {
    background.start(() => step(prepare))
    this
  }

  /**
    * Does on this thread what one task has to do now, if there is any. What fails reaches the caller, except the failure of a
    * policy that its retries handle.
    */
  def runNext(): Unit = take(tasks).foreach((claim, task) => task.run(store, claim, background))

  /**
    * Does what one task has to do now, or starts it if it runs apart, and returns how long to wait before the next step.
    */
  private def step(prepare: () -> Unit): FiniteDuration =
    Decider
      .attempt {
        // First, so that this runtime doesn't take what it still runs.
        take(if (leases.renew() && background.claims.size < MostApart) tasks else stepTasks) match {
          case Some((claim, task)) =>
            // The store may have swallowed the interruption of `close`.
            background.proceed()
            // A task that fails waits for its lease to end, and must not delay the others.
            def run(): Unit =
              Decider
                .attempt(task.run(store, claim, background))
                .fold(background.log(s"${task.describe(claim.partition.id)} failed. It is tried again in $lease.", _), identity)
            if (task.runsApart)
              background.startApart(claim) { () =>
                prepare()
                run()
              }
            else run()
            Duration.Zero
          case None                => Poll
        }
      }
      .fold(
        error => {
          background.log(s"Looking for the work of views, deadlines and policies failed. It is tried again in $Pause.", error)
          Pause
        },
        identity
      )
}

private[crucible] object Engine {

  /**
    * The engine of the model `M`.
    */
  type ForModel[M <: Model[?, ?]] = M match {
    case Model[g, w] => Engine[g, w]
  }

  // How long a runtime has a task that it takes, unless it renews its lease. A task that fails, or whose runtime stops, is taken
  // again after it.
  private val Lease     = 30.seconds
  // How many tasks run apart at once. The others wait, but not those of the steps.
  private val MostApart = 16
  // How long a runtime waits when it takes nothing, and when it can't reach the store.
  private val Poll      = 100.millis
  private val Pause     = 1.second

  // Members are found by reference, since an object may override equals.
  private def entryOf[A](all: List[A])(member: A => AnyRef, wanted: Decider | Subscriber): A =
    all.find(one => member(one) eq wanted).getOrElse {
      throw new IllegalArgumentException(s"${Members.name(wanted)} isn't listed by the model.")
    }
}
