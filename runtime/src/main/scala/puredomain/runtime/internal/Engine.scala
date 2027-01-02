package puredomain.runtime.internal

import scala.annotation.tailrec
import scala.concurrent.duration.*

import puredomain.{Decider, Model, Page, Query, Request, StateKeeper, Subscriber, Transaction, View}
import puredomain.internal.{Handler, Members, PageRequest, StateListing, ViewListing}
import puredomain.runtime.{DeadLetter, Formats, Store}
import puredomain.runtime.Store.Key

// Tests drive background work through `runNext` so failures reach the caller.
final private[puredomain] class Engine[G <: Handler, W <: Subscriber](
  model: Model[G, W],
  store: Store,
  formats: Formats[G, W],
  val capabilities: Seq[Any],
  clock: () -> Long = () => System.currentTimeMillis(),
  lease: FiniteDuration = Engine.Lease,
  keepOutcomes: Option[FiniteDuration] = None,
  isTest: Boolean = false
) {
  import Engine.*

  private val problems = Members.problems(model, capabilities) ++ Keys.problems(model.handlers ++ model.subscribers)
  if (problems.nonEmpty) throw new IllegalArgumentException(problems.mkString("\n"))

  private val background = new Background
  private val letters    = new DeadLetters(store, model.policies.map(Keys.nameOf), clock)
  private val queues     = new Queues
  private val values     = model.subscribers.collect {
    case view: View[?, ?] => new ViewValues(entryOf(formats.views)(_.view, view), store, queues)
  }
  private val instances  = model.aggregates.map(aggregate => openInstances(entryOf(formats.aggregates)(_.aggregate, aggregate)))
  private val recipients = instances ++ model.transactions.map(one => openTransaction(entryOf(formats.transactions)(_.transaction, one)))

  private def openInstances[C, I, S, Ev, Cmd](one: Formats.Aggregate[C, I, S, Ev, Cmd]): Instances[?] = {
    def reads(subscriber: Subscriber) = subscriber.on.all.exists(_.aggregate eq one.aggregate)
    val folds                         = values.filter(value => reads(value.view)).map(value => new value.Reader(one))
    val jobs                          = model.policies.filter(reads).map(new Jobs(_, one, this, letters, background, isTest))
    new Instances[one.aggregate.type](one.aggregate)(store, one, folds, jobs, letters, background, queues, clock, lease, isTest)
  }

  private def openTransaction[C](one: Formats.Transaction[C]): Recipient =
    new Transactions[one.transaction.type](one.transaction)(store, one, this, queues, clock)

  // Validate all rebuilds before starting any. A started rebuild cannot be refused.
  private val rebuilds = values.flatMap(_.rebuilds) ++ instances.flatMap(_.rebuilds)
  private val refusals = rebuilds.flatMap(_.refusal)
  if (refusals.nonEmpty) throw new IllegalArgumentException(refusals.mkString("\n"))
  rebuilds.foreach(_.start(clock()))

  private val tasks: Map[String, Task] = instances.flatMap(_.tasks).map(task => task.group -> task).toMap
  private val works                    = tasks ++ rebuilds.flatMap(_.passes)
  private val limits                   = model.policies.map(policy => (tasksOf(policy).map(_.group).toSet, policy.parallelism))
  private val leases                   = new Leases(works, limits, store, background, clock, lease, isTest)

  private def tasksOf(part: Decider | Subscriber): Iterable[Task] = tasks.values.filter(_.part eq part)

  def send[E, A](request: Request[?, E, A], context: request.aggregate.Context, id: String | None.type): Either[E, A] = {
    def commandId(owner: => String): Option[CommandId] = id match {
      case id: String => Some(CommandId(id, Key(Keys.Outcomes, Keys.outcome(owner, id)), keepOutcomes))
      case None       => None
    }
    recipientOf(request.aggregate).send(request, context, commandId(_))
  }

  def query[E, A](query: Query[?, E, A], context: query.aggregate.Context): Either[E, A] = {
    val instances = instancesOf(query.aggregate)
    query.aggregate.answer(instances.state(query.id), instances.callOf(context, query.id))(query.read)
  }

  // Reference equality in entryOf guarantees the singleton types used in these casts.
  def instancesOf(aggregate: Decider): Instances[aggregate.type] =
    entryOf(instances)(_.aggregate, aggregate).asInstanceOf[Instances[aggregate.type]]

  def recipientOf(handler: Handler): Recipient { val aggregate: handler.type } =
    entryOf(recipients)(_.aggregate, handler).asInstanceOf[Recipient { val aggregate: handler.type }]

  private def valuesOf(view: View[?, ?]): ViewValues[view.Key, view.Value] =
    entryOf(values)(_.view, view).asInstanceOf[ViewValues[view.Key, view.Value]]

  def read(entry: View.Entry[View[?, ?]]): entry.view.Value = valuesOf(entry.view).read(entry.key)

  def read[A](page: PageRequest[ViewListing[View[?, ?], A]]): Page[A] = {
    val listing = page.listing
    valuesOf(listing.view).read(page, listing.group, listing.line)
  }

  def query[A](page: PageRequest[StateListing[StateKeeper, A]]): Page[A] = {
    val listing = page.listing
    instancesOf(listing.aggregate).read(page, listing.at, listing.line)
  }

  def lag(part: Decider | Subscriber): FiniteDuration = store.lag(tasksOf(part).flatMap(_.lagGroups).toSet)

  export letters.{all as deadLetters, drop}

  def replay(letter: DeadLetter): Boolean = letters.replay(letter, tasks)

  def close(): Unit = background.close(() => leases.giveBack())

  // `prepare` runs first on the thread of each task.
  def start(prepare: () -> Unit = () => ()): this.type = {
    background.start(() => step(prepare))
    leases.start()
    background.repeat("puredomain-outcomes") { () =>
      Decider.attempt(removeOutcomes()).fold(background.log("Removing the old outcomes failed. It is tried again in a minute.", _), identity)
      1.minute
    }
    this
  }

  // Check the versions returned by take to avoid deleting a newer outcome for the same id.
  @tailrec private def removeOutcomes(): Unit = {
    val old = store.take(Set(Keys.Outcomes), Lease, MostOutcomes)
    if (old.nonEmpty) store.write(expect = old.map((key, row) => key -> row.version).toMap, remove = old.map(_._1).toSet): Unit
    background.proceed()
    if (old.size == MostOutcomes) removeOutcomes()
  }

  def runNext(): Unit = leases.due(limit = 1).foreach(_.run())

  private def step(prepare: () -> Unit): FiniteDuration =
    Decider
      .attempt {
        val due   = leases.due()
        val delay = if (due.isEmpty) Poll else Duration.Zero
        due.foreach { task =>
          background.startTask { () =>
            prepare()
            task.run()
          }
        }
        delay
      }
      .fold(
        error => {
          background.log(s"Looking for the work of views, deadlines and policies failed. It is tried again in $Pause.", error)
          Pause
        },
        identity
      )
}

private[puredomain] object Engine {
  private val Lease = 10.seconds
  private val Poll  = 100.millis
  private val Pause = 1.second

  private val MostOutcomes = 1000

  // By reference, since an object may override equals.
  private def entryOf[A](all: List[A])(member: A => AnyRef, wanted: Handler | Subscriber): A =
    all.find(one => member(one) eq wanted).getOrElse {
      throw new IllegalArgumentException(s"${Model.nameOf(wanted.getClass)} isn't listed by the model.")
    }
}
