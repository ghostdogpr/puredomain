package crucible.runtime.internal

import scala.concurrent.duration.*

import crucible.{Decider, Model, Query, Request, Subscriber, View}
import crucible.internal.Members
import crucible.runtime.{Formats, Store}

/**
  * Runs a model on a store: it decides commands, answers queries and reads views for callers, and folds events, fires
  * deadlines and runs the jobs of policies in the background, until it is closed.
  */
final private[runtime] class Engine[C, V] private (
  store: Store { type Stored = V },
  instances: List[Instances[C, V, ?]],
  values: List[ViewValues[V, ?, ?]],
  jobs: List[Jobs[C, V]],
  letters: DeadLetters[V],
  background: Background,
  prepare: () -> Unit
) {
  import Engine.*

  def send[E, A](request: Request[Model.Member[C], E, A], context: C, id: Option[String]): Either[E, A] =
    of(request.aggregate).send(request.id, request.command, context, id)(request.decide)

  def query[E, A](query: Query[Model.Member[C], E, A], context: C): Either[E, A] = of(query.aggregate).answer(query.id, context)(query.read)

  def read(entry: View.Entry[View[?, ?]]): entry.view.Value =
    entryOf(values)(_.view, entry.view).asInstanceOf[ViewValues[V, entry.view.Key, entry.view.Value]].read(entry.key)

  export letters.{all as deadLetters, drop, replay}

  /**
    * Stops the background work. What it was doing is left in the store, where any runtime can take it.
    */
  def close(): Unit = background.close()

  // The instances and the values are those of the member found, but the compiler can't tell.
  private def of(aggregate: Model.Member[C]): Instances[C, V, aggregate.type] =
    entryOf(instances)(_.aggregate, aggregate).asInstanceOf[Instances[C, V, aggregate.type]]

  private val work: Map[String, Work[V]] = (instances.flatMap(_.work) ++ jobs.map(_.work)).map(one => one.queue -> one).toMap
  private val queues                     = work.keys.toList

  /**
    * Does the work of one line, and returns how long to wait before the next step.
    */
  private def step(): FiniteDuration =
    attempt {
      store.take(queues, Lease, Most).flatMap(taken => work.get(taken.queue).map((taken, _))) match {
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

private[runtime] object Engine {

  /**
    * The engine of the model `M`, whose context is all that its type tells.
    */
  type ForModel[M <: Model[?, ?, ?]] = M match {
    case Model[c, g, w] => Engine[c, ?]
  }

  // How long a runtime holds the work it takes. Work that fails, or whose runtime stops, is taken again after it.
  private val Lease = 30.seconds
  // Of how many commands a runtime folds the events at once, within the time of a lease.
  private val Most  = 100
  // How long a runtime waits when it takes nothing, and when it can't reach the store.
  private val Poll  = 100.millis
  private val Pause = 1.second

  /**
    * Opens the engine of `model`, which calls `prepare` on the thread of each policy's handling, before it. It fails, naming each
    * problem, when the model can't run.
    */
  def open[C, G <: Model.Member[C], W <: Subscriber, V, F[_]](
    model: Model[C, G, W],
    store: Store { type Stored = V },
    formats: Formats[C, G, W, V, F],
    capabilities: Seq[Any],
    prepare: () -> Unit = () => ()
  ): Engine[C, V] = {
    val policies   = Members.bind(model, capabilities).fold(problems => throw new IllegalArgumentException(problems.mkString("\n")), identity)
    val background = new Background
    val values     = model.subscribers.collect { case view: View[?, ?] => new ViewValues(entryOf(formats.views)(_.view, view), store, background) }
    val reads      = policies.flatMap(bound => Model.distinctMembers(bound.policy.on.all.map(_.aggregate)).map((bound, _)))

    // Its type parameters name the types of the member.
    def instancesOf[I, S, Ev, Cmd](one: Formats.Aggregate[C, V, I, S, Ev, Cmd]): Instances[C, V, ?] = {
      val folding = values.filter(_.view.on.all.exists(_.aggregate eq one.aggregate))
      val queues  = reads.collect { case (bound, aggregate) if aggregate eq one.aggregate => Jobs.queue(Members.name(bound.policy), one.name) }
      new Instances[C, V, one.aggregate.type](one.aggregate)(store, formats.context, one, folding, queues)
    }

    val instances = model.aggregates.map(aggregate => instancesOf(entryOf(formats.aggregates)(_.aggregate, aggregate)))
    val letters   = new DeadLetters[V](store, policies.map(bound => Members.name(bound.policy)))
    val jobs      = reads.map { (bound, aggregate) =>
      new Jobs[C, V](bound, entryOf(formats.aggregates)(_.aggregate, aggregate), store, entryOf(instances)(_.aggregate, _), letters, background)
    }
    val engine    = new Engine[C, V](store, instances, values, jobs, letters, background, prepare)
    background.start(() => engine.step())
    engine
  }

  // Members are found by reference, since an object may override equals.
  private def entryOf[A](all: List[A])(member: A => AnyRef, wanted: Decider | Subscriber): A =
    all.find(one => member(one) eq wanted).getOrElse {
      throw new IllegalArgumentException(s"${Members.name(wanted)} isn't listed by the model.")
    }
}
