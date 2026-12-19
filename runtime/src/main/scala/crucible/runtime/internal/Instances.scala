package crucible.runtime.internal

import java.util.UUID

import scala.annotation.tailrec
import scala.collection.immutable.VectorMap
import scala.concurrent.duration.*
import scala.util.{Failure, Success, Try}

import crucible.{Decider, Step}
import crucible.runtime.{Formats, IdReuse, Store}
import crucible.runtime.Store.*
import crucible.runtime.internal.Cache.Snapshot
import crucible.runtime.internal.Records.{Deadline, Job, Receipt}

/**
  * Decides the commands and answers the queries of the instances of `aggregate`, on the states that it caches or loads.
  * Their events go to the tasks of `views`, and to those that `policies` names. The time of their deadlines is that of `clock`, in
  * milliseconds. The invariants are only checked in a test.
  */
final private[crucible] class Instances[C, D <: Decider](val aggregate: D)(
  store: Store,
  formats: Formats.Aggregate[C, aggregate.Context, aggregate.Id, aggregate.State, aggregate.Event, aggregate.AnyCommand],
  views: List[ViewValues[?, ?]],
  policies: List[String],
  clock: () -> Long,
  isTest: Boolean
) {
  private type Current = Snapshot[aggregate.State]

  private val cache = new Cache[Partition, aggregate.State]

  // The history of an event-sourced instance is kept, and the state of any other one.
  private val content: Key = Records.key(if (aggregate.keepsHistory) "history" else "state")

  private def name: String = formats.name

  // Sends the commands that the instances schedule.
  private val firing: Task =
    new Task(s"scheduled/$name", runsApart = false)(id => s"A command scheduled by $name $id")(fire)

  // Each folds the events of a view. Its task is named after both, so that a runtime whose version of the view doesn't read
  // this aggregate leaves its events to the others.
  private val folds: List[Task] = views.map(foldTask(_))

  private def foldTask[K, A](view: ViewValues[K, A]): Task =
    new Task(s"events/${view.name}/$name", runsApart = false)(id => s"Folding the events of $name $id into ${view.name}")(
      fold(view)
    )

  /**
    * The background work of these instances.
    */
  def tasks: List[Task] = firing :: folds

  /**
    * Decides `command` with `decide`, again as long as its instance changed before its outcome was saved.
    */
  def send[E, A](id: aggregate.Id, command: aggregate.AnyCommand, context: aggregate.Context, as: Option[String])(
    decide: aggregate.Decide[E, A]
  ): Either[E, A] =
    new Sending[E, A](instanceOf(id), id, command, context, as.fold(Origin.Send)(Origin.SendWithId(_)))(decide).settle()

  /**
    * Sends the first scheduled command that is due, unless another runtime did. When its instance changes meanwhile, or
    * schedules another one, it is released.
    */
  private def fire(turn: Task.Turn): Unit =
    (turn.progress.deadlines ++ turn.entries.map(entry => Records.deadline.decode(entry.text))).sortBy(_.due) match {
      // An entry that isn't read yet may be due before these.
      case first +: others if turn.isLast && first.due <= clock() =>
        val id      = formats.id.decode(turn.partition.id)
        val command = formats.command.decode(first.command)
        val context = formats.context.decode(first.context)
        val origin  = Origin.Deadline(turn, others)
        val sending = new Sending[Any, Any](turn.partition, id, command, context, origin)(aggregate.request(id, command).decide)
        if (sending.attemptOnStored().isEmpty) turn.release()
      case deadlines                                              => turn.finish(waitFor(turn, deadlines))
    }

  /**
    * A batch that completes `turn`, whose task goes on when the first of `deadlines` is due.
    */
  private def waitFor(turn: Task.Turn, deadlines: Vector[Deadline]): Batch = turn.completion(deadlines, delayTo(deadlines))

  // The time until the first of `deadlines` is due, if there is any.
  private def delayTo(deadlines: Vector[Deadline]): Option[FiniteDuration] =
    deadlines.minByOption(_.due).map(first => (first.due - clock()).max(0L).millis)

  /**
    * What `aggregate` reads of the model's `context`, which is `()` if it reads none.
    */
  def contextOf(context: C): aggregate.Context = formats.contextOf(context)

  def state(id: aggregate.Id): aggregate.State = readLatest(instanceOf(id)).state

  /**
    * Folds the events of `turn` into `values`. The first case of the view that matches an event folds it.
    */
  private def fold[K, A](values: ViewValues[K, A])(turn: Task.Turn): Unit = {
    val id      = formats.id.decode(turn.partition.id)
    val folds   = values.view.on.all.filter(_.aggregate eq aggregate)
    val events  = turn.entries.flatMap(entry => Records.events.decode(entry.text).map(event => (entry.position, formats.event.decode(event))))
    val changes = events.flatMap { (position, event) =>
      // The events are those of the aggregate that the fold names, but the compiler can't tell.
      val matches = folds.iterator.flatMap(from => from.changes((id, event).asInstanceOf[(from.aggregate.Id, from.aggregate.Event)]))
      matches.take(1).flatMap(_.map((key, change) => (position = position, key = key, change = change)))
    }
    if (values.fold(turn.partition, changes)) turn.finish() else turn.release()
  }

  private def instanceOf(id: aggregate.Id): Partition = Partition(s"aggregate/$name", formats.id.encode(id))

  /**
    * The stored state of `instance`, which is only decoded if it isn't the cached one.
    */
  private def readLatest(instance: Partition): Current = {
    val base    = cache.get(instance).getOrElse(Snapshot(0L, aggregate.initial))
    val current =
      if (aggregate.keepsHistory) {
        val history = store.read(instance, content, base.version, Int.MaxValue)
        val events  = history.map(entry => formats.event.decode(entry.text))
        Snapshot(base.version + events.size, aggregate.replay(base.state, events))
      } else {
        val state = store.get(instance, Set(content)).get(content)
        state.fold(base)(s => if (s.version == base.version) base else Snapshot(s.version, formats.state.decode(s.text)))
      }
    cache.put(instance, current)
  }

  /**
    * Where a command comes from: a send without an id, a send with the id `as` that keeps its receipt, or a deadline, whose
    * decision completes `turn`, which leaves `others`.
    */
  private enum Origin(val as: Option[String]) {
    case Send                                                        extends Origin(None)
    case SendWithId(id: String)                                      extends Origin(Some(id))
    case Deadline(turn: Task.Turn, others: Vector[Records.Deadline]) extends Origin(None)
  }

  /**
    * A command sent to `instance` from `origin`.
    */
  final private class Sending[E, A](
    instance: Partition,
    id: aggregate.Id,
    command: aggregate.AnyCommand,
    context: aggregate.Context,
    origin: Origin
  )(decide: aggregate.Decide[E, A]) {

    def settle(): Either[E, A] = cache.get(instance).flatMap(attempt(_, fresh = false)).getOrElse(settleOnStored())

    @tailrec private def settleOnStored(): Either[E, A] = attemptOnStored() match {
      case Some(outcome) => outcome
      case None          => settleOnStored()
    }

    def attemptOnStored(): Option[Either[E, A]] = Try(readLatest(instance)) match {
      case Success(current) => attempt(current, fresh = true)
      case Failure(error)   => Some(firstOutcomeOrFail(error))
    }

    /**
      * Decides the command on `current` and saves what it changes, or returns `None` if `current` isn't the stored state.
      */
    private def attempt(current: Current, fresh: Boolean): Option[Either[E, A]] = Try(decideOn(current)) match {
      case Success((outcome, Some((after, batch)))) =>
        Try(store.write(instance, batch)) match {
          case Success(true)  =>
            cache.put(instance, after): Unit
            Some(outcome)
          case Success(false) => readReceipt().map(firstOutcome(_, _))
          // The write may have been done even so, or done before.
          case Failure(error) => Some(firstOutcomeOrFail(error))
        }
      // Nothing is saved, so a decision on a cached state is checked here.
      case Success((outcome, None))                 =>
        if (fresh) Some(outcome) else Option.when(readLatest(instance).version == current.version)(outcome)
      // What fails on a cached state may not fail on the stored one.
      case Failure(error)                           => if (fresh) Some(firstOutcomeOrFail(error)) else None
    }

    /**
      * The outcome of the command on `current`, with what it leaves and what to write, if anything.
      */
    private def decideOn(current: Current): (Either[E, A], Option[(Current, Batch)]) = {
      val decision = aggregate.run(current.state, context, id)(decide)
      if (isTest) decision.foreach(decided => checkInvariants(new Step(current.state, command, decided.events, decided.after, context, id)))
      val outcome  = decision.map(_.reply)
      val after    = decision.fold(_ => current.state, _.after)
      val events   = decision.fold(_ => Vector.empty, _.events)
      val plans    = decision.fold(_ => Vector.empty, _.deadlines)
      // By reference, since equal states can still differ, such as maps in another order.
      val changed  = events.nonEmpty || (after.asInstanceOf[AnyRef] ne current.state.asInstanceOf[AnyRef])
      val write    = Option.when(changed || plans.nonEmpty || origin != Origin.Send) {
        lazy val from  = formats.context.encode(context)
        val eventTexts = events.map(formats.event.encode)
        val now        = clock()
        val deadlines  = plans.map(d => Records.Deadline(now + d.after.millis.max(0L), formats.command.encode(d.command), from))
        val schedule   = origin match {
          case Origin.Deadline(turn, others) => Some(waitFor(turn, others ++ deadlines))
          case _                             =>
            delayTo(deadlines).map(delay => Task.delivery(firing.name, deadlines.map(Records.deadline.encode), Wake.Advance(delay)))
        }
        val receipts   = origin.as.map(as => receipt(as) -> encodeReceipt(outcome, from)).toMap
        // The version counts the events of an event-sourced instance, and the writes of the state of any other one.
        val version    = current.version + (if (aggregate.keepsHistory) events.size else if (changed) 1 else 0)
        val state      = Option.when(changed && !aggregate.keepsHistory)(content -> formats.state.encode(after))
        val history    = Option.when(changed && aggregate.keepsHistory)(content -> eventTexts)
        val deliveries =
          if (events.isEmpty) Nil
          else
            folds.map(task => Task.delivery(task.name, Vector(Records.events.encode(eventTexts)))) ++
              policies.map(task => Task.delivery(task, eventTexts.map(event => Records.job.encode(Job(UUID.randomUUID().toString, event)))))
        val batch      = Batch(
          expect = receipts.map((key, _) => key -> 0L) + (content -> current.version),
          put = receipts ++ state,
          append = history.toMap,
          // In the order in which a test runs the tasks.
          wake = VectorMap.empty
        )
        (Snapshot(version, after), (schedule ++ deliveries).foldLeft(batch)(Task.merge))
      }
      (outcome, write)
    }

    private def checkInvariants(step: aggregate.AnyStep): Unit =
      aggregate.brokenInvariants(Right(step)).foreach { (rules, cause) =>
        val caller = Some(context).filterNot(_ == ()).fold("")(c => s" from $c")
        throw new AssertionError(s"$name $id broke $rules with $command$caller:\n  before: ${step.before}\n  after:  ${step.after}", cause.orNull)
      }

    private def receipt(as: String): Key = Records.key("receipt", as)

    private def encodeReceipt(outcome: Either[E, A], from: String): String = {
      val (rejection, value) = formats.outcomes(command).encode(outcome)
      Records.receipt.encode(Receipt(formats.command.encode(command), from, rejection, value))
    }

    private def readReceipt(): Option[(String, String)] = origin.as.flatMap { as =>
      val key = receipt(as)
      store.get(instance, Set(key)).get(key).map(receipt => (as, receipt.text))
    }

    /**
      * The first outcome of a command that fails now, if it was sent before with the same id, when the state was another one.
      * Otherwise it fails with `error`, even if the receipt can't be read.
      */
    private def firstOutcomeOrFail(error: Throwable): Either[E, A] =
      Try(readReceipt()).toOption.flatten.fold(throw error)(firstOutcome(_, _))

    /**
      * The outcome in the receipt `first`, which has the id `as` of this command, if it is that of the same one.
      */
    private def firstOutcome(as: String, first: String): Either[E, A] = {
      val kept   = Records.receipt.decode(first)
      val isSame = formats.command.decode(kept.command) == command && formats.context.decode(kept.context) == context
      // The outcome has the types of this command's, since it is the outcome of the same one.
      if (isSame) formats.outcomes(command).decode(kept.rejection, kept.outcome).asInstanceOf[Either[E, A]]
      else throw IdReuse(name, id.toString, as)
    }
  }
}
