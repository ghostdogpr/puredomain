package puredomain.runtime.internal

import scala.concurrent.duration.*

import puredomain.{Decider, Model, Query, Request, Subscriber, Transaction, View}
import puredomain.internal.{Handler, Members}
import puredomain.runtime.{DeadLetter, Formats, IdReuse, Store}

// Runs a model on a store: it decides commands, answers queries and reads views, and does the rest of the work in the
// background. The engine of a test has no background, so `runNext` does this work instead. It also checks the
// invariants, and lets an AssertionError that a policy throws reach the caller.
final private[puredomain] class Engine[G <: Handler, W <: Subscriber](
  model: Model[G, W],
  shared: Store,
  formats: Formats[G, W],
  val capabilities: Seq[Any],
  clock: () -> Long = () => System.currentTimeMillis(),
  lease: FiniteDuration = Engine.Lease,
  isTest: Boolean = false
) {
  import Engine.*

  private val problems = Members.problems(model, capabilities)
  if (problems.nonEmpty) throw new IllegalArgumentException(problems.mkString("\n"))

  private val store      = shared.withFormats(formats)
  private val policies   = model.policies.map(entryOf(formats.policies)(_.policy, _))
  private val background = new Background
  private val leases     = new Leases(store, background, lease)
  private val letters    = new DeadLetters(store, policies.map(_.name))
  private val values     = model.subscribers.collect {
    case view: View[?, ?] => new ViewValues(entryOf(formats.views)(_.view, view), store, background)
  }
  private val queues     = new Queues
  private val instances  = model.aggregates.map(aggregate => openInstances(entryOf(formats.aggregates)(_.aggregate, aggregate)))
  private val recipients = instances ++ model.transactions.map(one => openTransaction(entryOf(formats.transactions)(_.transaction, one)))

  // A method, so that its type parameters name the types of the aggregate.
  private def openInstances[C, I, S, Ev, Cmd](one: Formats.Aggregate[C, I, S, Ev, Cmd]): Instances[?] = {
    def reads(subscriber: Subscriber) = subscriber.on.all.exists(_.aggregate eq one.aggregate)
    val folds                         = values.filter(value => reads(value.view)).map(value => new value.Reader(one))
    val jobs                          = policies.filter(format => reads(format.policy)).map(new Jobs(_, one, this, letters, background, lease, isTest).task)
    new Instances[one.aggregate.type](one.aggregate)(store, one, folds, jobs, background, queues, clock, lease, isTest)
  }

  private def openTransaction[C](one: Formats.Transaction[C]): Recipient =
    new Transactions[one.transaction.type](one.transaction)(store, one, this, queues, clock)

  private val tasks: Map[String, Task] = instances.flatMap(_.tasks).map(task => task.name -> task).toMap
  private val works: Map[String, Work] = tasks ++ values.flatMap(_.passes)
  private val (apartWorks, stepWorks)  = works.partition(_._2.runsApart)

  def send[E, A](request: Request[?, E, A], context: request.aggregate.Context): Either[E, A] =
    recipientOf(request.aggregate).send(request, context, None)

  def send[E, A](request: Request[?, E, A], context: request.aggregate.Context, id: String): Either[E | IdReuse, A] =
    recipientOf(request.aggregate).send(request, context, Some(CommandId(id, identity)))

  def query[E, A](query: Query[?, E, A], context: query.aggregate.Context): Either[E, A] = {
    val instances = instancesOf(query.aggregate)
    query.aggregate.answer(instances.state(query.id), instances.callOf(context, query.id))(query.read)
  }

  // Here and below, this is what runs this member of the model, but the compiler can't tell.
  def instancesOf(aggregate: Decider): Instances[aggregate.type] =
    entryOf(instances)(_.aggregate, aggregate).asInstanceOf[Instances[aggregate.type]]

  def recipientOf(handler: Handler): Recipient { val aggregate: handler.type } =
    entryOf(recipients)(_.aggregate, handler).asInstanceOf[Recipient { val aggregate: handler.type }]

  def read(entry: View.Entry[View[?, ?]]): entry.view.Value =
    entryOf(values)(_.view, entry.view).asInstanceOf[ViewValues[entry.view.Key, entry.view.Value]].read(entry.key)

  export letters.{all as deadLetters, drop}

  def replay(letter: DeadLetter): Boolean = letters.replay(letter, tasks)

  def close(): Unit = background.close()

  private def take(works: Map[String, Work], limit: Int): Vector[(Store.Claim, Work)] =
    if (works.isEmpty || limit == 0) Vector.empty
    else store.take(works.keySet, lease, limit).flatMap(claim => works.get(claim.key.name).map((claim, _)))

  // `prepare` runs first on the thread of each handling of a policy and of each rebuild.
  def start(prepare: () -> Unit = () => ()): this.type = {
    background.start(() => step(prepare))
    this
  }

  // Runs one task that is due on this thread, if there is any, and lets its failure reach the caller.
  def runNext(): Unit = take(works, limit = 1).foreach((claim, work) => work.run(store, claim, background))

  // Starts the tasks that are due and run on their own threads, as many as there are free places. Then runs one of the
  // others, and returns how long to wait before the next step. It takes only one of these, since the lease of a second
  // one could end while it waits for the first one.
  private def step(prepare: () -> Unit): FiniteDuration =
    Decider
      .attempt {
        // Renews the leases first, so that this runtime doesn't take a task that it still runs.
        val apart = take(apartWorks, if (leases.renew()) MostApart - background.claims.size else 0)
        apart.foreach { (claim, work) =>
          logFailure(claim, work) {
            background.startApart(claim) { () =>
              prepare()
              logFailure(claim, work)(work.run(store, claim, background))
            }
          }
        }
        // The store may have swallowed the interruption of `close`.
        background.proceed()
        val own   = take(stepWorks, limit = 1)
        background.proceed()
        own.foreach((claim, work) => logFailure(claim, work)(work.run(store, claim, background)))
        if (apart.isEmpty && own.isEmpty) Poll else Duration.Zero
      }
      .fold(
        error => {
          background.log(s"Looking for the work of views, deadlines and policies failed. It is tried again in $Pause.", error)
          Pause
        },
        identity
      )

  // A task that fails is taken again at the end of its lease, and the others go on meanwhile.
  private def logFailure(claim: Store.Claim, work: Work)(run: => Unit): Unit =
    Decider
      .attempt(run)
      .fold(background.log(s"${work.describe(claim.key.id)} failed. It is taken again in $lease.", _), identity)
}

private[puredomain] object Engine {
  type ForModel[M <: Model[?, ?]] = M match {
    case Model[g, w] => Engine[g, w]
  }

  // How long a runtime keeps a task without renewing its lease. After that, any runtime can take the task again.
  private val Lease     = 30.seconds
  // How many tasks run on their own threads at once.
  private val MostApart = 16
  // How long to wait when no task is due, and when the store fails.
  private val Poll      = 100.millis
  private val Pause     = 1.second

  // By reference, since an object may override equals.
  private def entryOf[A](all: List[A])(member: A => AnyRef, wanted: Handler | Subscriber): A =
    all.find(one => member(one) eq wanted).getOrElse {
      throw new IllegalArgumentException(s"${Model.nameOf(wanted.getClass)} isn't listed by the model.")
    }
}
