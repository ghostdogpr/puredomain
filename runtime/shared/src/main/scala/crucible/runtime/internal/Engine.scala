package crucible.runtime.internal

import scala.concurrent.duration.*

import kyo.compat.*

import crucible.{Decider, Model, Policy, Query, Request, Subscriber, View}
import crucible.internal.Members
import crucible.runtime.{Formats, Store}
import crucible.runtime.internal.Operations.*

/**
  * Runs a model on a store, in the effect of the backend: it decides commands, answers queries and reads views for callers,
  * and folds events, fires deadlines and runs the jobs of policies in the background, until it is closed.
  */
final private[runtime] class Engine[C, V] private (
  store: Store { type Stored = V },
  instances: List[Instances[C, V, ?]],
  values: List[ViewValues[V, ?, ?]],
  jobs: List[Jobs[C, V]],
  letters: DeadLetters[V],
  stop: CLatch,
  stopped: CLatch
) {
  import Engine.*

  private val background = new Background(stop)

  def send[E, A](request: Request[Model.Member[C], E, A], context: C, id: Option[String]): CIO[Either[E, A]] =
    of(request.aggregate).send(request.id, request.command, context, id)(request.decide)

  def query[E, A](query: Query[Model.Member[C], E, A], context: C): CIO[Either[E, A]] = of(query.aggregate).answer(query.id, context)(query.read)

  def read(entry: View.Entry[View[?, ?]]): CIO[entry.view.Value] =
    listed(values)(_.view, entry.view).asInstanceOf[ViewValues[V, entry.view.Key, entry.view.Value]].read(entry.key)

  export letters.{all as deadLetters, drop, replay}

  /**
    * Stops the background work, and returns once it has stopped. What it was doing is left in the store, where any runtime
    * can take it.
    */
  def close: CIO[Unit] = stop.release.flatMap(_ => stopped.await)

  private def start: CIO[Unit] =
    CFiber.init(CIO.ensure(stopped.release)(background.repeat(step))).unit

  // The instances and the values are those of the member found, but the compiler can't tell.
  private def of(aggregate: Model.Member[C]): Instances[C, V, aggregate.type] =
    listed(instances)(_.aggregate, aggregate).asInstanceOf[Instances[C, V, aggregate.type]]

  private val work: Map[String, Work[V]] = (instances.flatMap(_.work) ++ jobs.map(_.work)).map(one => one.queue -> one).toMap
  private val queues                     = work.keys.toList

  private def step: CIO[Unit] =
    background.attempt(stored(store)(_.take(queues, Lease, Most)).flatMap { taken =>
      taken.flatMap(one => work.get(one.queue).map((one, _))) match {
        // Work that fails waits for its lease to end, and must not delay the others.
        case Some((taken, one)) =>
          background.attempt(one.handle(taken))(logged(s"${one.describe(taken.id)} failed. It is tried again in $Lease.", _))
        case None               => CIO.sleep(Poll)
      }
    })(e => logged("The store can't be reached for views, deadlines and policies.", e).flatMap(_ => CIO.sleep(Pause)))

  private def logged(message: String, error: Throwable): CIO[Unit] = CIO.defer(logger.log(System.Logger.Level.ERROR, message, error))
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
  // How many events a runtime folds at once, so that it can do it in the time of a lease.
  private val Most  = 100
  // How long a runtime waits when there is nothing to take, and when it can't reach the store.
  private val Poll  = 100.millis
  private val Pause = 1.second

  private lazy val logger = System.getLogger("crucible.runtime")

  /**
    * Opens the engine of `model`, which runs its policies only with `await`. It fails, naming each problem, when the model
    * can't run.
    */
  def open[C, G <: Model.Member[C], W <: Subscriber, V, F[_]](
    model: Model[C, G, W],
    store: Store { type Stored = V },
    formats: Formats[C, G, W, V, F],
    capabilities: Seq[Any],
    await: Option[Jobs.Await]
  ): CIO[Engine[C, V]] = {
    val policies = model.subscribers.collect { case policy: Policy[?] => policy }
    val problems = Members.problems(model, capabilities)
    if (problems.nonEmpty) throw new IllegalArgumentException(problems.mkString("\n"))
    val values   = model.subscribers.collect { case view: View[?, ?] => new ViewValues(listed(formats.views)(_.view, view), store) }
    val reads    = policies.flatMap(policy => Model.once(policy.on.all.map(_.aggregate)).map((policy, _)))

    // Its type parameters name the types of the member.
    def instancesOf[I, S, Ev, Cmd](one: Formats.Aggregate[C, V, I, S, Ev, Cmd]): Instances[C, V, ?] = {
      val folding = values.filter(_.view.on.all.exists(_.aggregate eq one.aggregate))
      val queues  = reads.collect { case (policy, aggregate) if aggregate eq one.aggregate => Jobs.queue(Members.name(policy), one.name) }
      new Instances[C, V, one.aggregate.type](one.aggregate)(store, formats.context, one, folding, queues)
    }

    val instances = model.aggregates.map(aggregate => instancesOf(listed(formats.aggregates)(_.aggregate, aggregate)))
    val letters   = new DeadLetters[V](store, policies.map(Members.name))
    val jobs      = for {
      waits               <- await.toList
      (policy, aggregate) <- reads
    } yield new Jobs[C, V](
      policy,
      listed(formats.aggregates)(_.aggregate, aggregate),
      store,
      capabilities,
      listed(instances)(_.aggregate, _),
      letters,
      waits
    )
    CLatch.init(1).flatMap { stop =>
      CLatch.init(1).flatMap { stopped =>
        val engine = new Engine[C, V](store, instances, values, jobs, letters, stop, stopped)
        engine.start.map(_ => engine)
      }
    }
  }

  // Members are found by reference, since an object may override equals.
  private def listed[A](all: List[A])(member: A => AnyRef, wanted: Decider | Subscriber): A =
    all.find(one => member(one) eq wanted).getOrElse {
      throw new IllegalArgumentException(s"${Members.name(wanted)} isn't listed by the model.")
    }
}
