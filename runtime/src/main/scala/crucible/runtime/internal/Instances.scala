package crucible.runtime.internal

import java.time.Instant
import java.util.UUID

import scala.annotation.tailrec
import scala.collection.immutable.VectorMap
import scala.concurrent.duration.*
import scala.util.{Failure, Success, Try}

import crucible.{Call, Decider, Request, Step}
import crucible.runtime.{Formats, IdReuse, Store}
import crucible.runtime.Store.*
import crucible.runtime.internal.Cache.Snapshot
import crucible.runtime.internal.Records.{Batch, Deadline, Job, Receipt}

/**
  * Decides the commands and answers the queries of the instances of `aggregate`, on the states that it caches or loads.
  * Their events go to the tasks of the views that match them, `folds`, and to those of policies, `jobs`. The time is
  * that of `clock`, in milliseconds. The invariants are only checked in a test.
  */
final private[crucible] class Instances[D <: Decider](val aggregate: D)(
  store: Store,
  formats: Formats.Aggregate[aggregate.Context, aggregate.Id, aggregate.State, aggregate.Event, aggregate.AnyCommand],
  folds: List[ViewValues[?, ?]#Reader[aggregate.Id, aggregate.Event]],
  jobs: List[Task],
  clock: () -> Long,
  isTest: Boolean
) {
  private type Current    = Snapshot[aggregate.State]
  private type Sent[E, A] = Request[?, E, A] { val aggregate: Instances.this.aggregate.type }

  private val cache = new Cache[Partition, aggregate.State]

  // The history of an event-sourced instance is kept, and the state of any other one. Both come before a receipt in the order of the keys,
  // so that a store that writes them in this order has nothing to undo when a receipt that comes with no other change conflicts.
  private val content: Key = if (formats.state.isLeft) Records.history else Records.key("latest-state")

  private def name: String = formats.name

  // Sends the commands that the instances schedule.
  private val firing: Task =
    new Task(List("scheduled", name), runsApart = false)(id => s"A command scheduled by $name $id")(fire)

  // What a send writes for the commands that it schedules, if there are any.
  private val deliver: Vector[Deadline] -> Option[Map[Key, Change]] = deadlines =>
    delayTo(deadlines).map(delay => firing.delivery(deadlines.map(Records.deadline.encode), Wake.Advance(delay)))

  /**
    * The background work of these instances.
    */
  def tasks: List[Task] = firing :: folds.map(_.task) ++ jobs

  /**
    * Decides the command of `request`, again as long as its instance changed before its outcome was saved.
    */
  def send[E, A](request: Sent[E, A], context: aggregate.Context, as: Option[CommandId[E]]): Either[E, A] = {
    val instance = instanceOf(request.id)
    new Sending(instance, request, context, as, deliver).settle(cache.get(instance))
  }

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
        val sending = new Sending(turn.partition, aggregate.request(id, command), context, None, added => Some(waitFor(turn, others ++ added)))
        if (sending.attempt(None).isEmpty) turn.release()
      case deadlines                                              => turn.finish(deadlines, delayTo(deadlines))
    }

  /**
    * The changes that complete `turn`, whose task goes on when the first of `deadlines` is due.
    */
  private def waitFor(turn: Task.Turn, deadlines: Vector[Deadline]): Map[Key, Change] = turn.completion(deadlines, delayTo(deadlines))

  // The time until the first of `deadlines` is due, if there is any.
  private def delayTo(deadlines: Vector[Deadline]): Option[FiniteDuration] =
    deadlines.minByOption(_.due).map(first => Task.delay(first.due - clock()))

  def callOf(context: aggregate.Context, id: aggregate.Id): Call[aggregate.Context, aggregate.Id] =
    new Call(context, id, Instant.ofEpochMilli(clock()))

  def state(id: aggregate.Id): aggregate.State = readLatest(instanceOf(id)).state

  private def instanceOf(id: aggregate.Id): Partition = Records.instance(name, formats.id.encode(id))

  /**
    * The stored state of `instance`, which is only decoded if it isn't the cached one.
    */
  private def readLatest(instance: Partition): Current = {
    val base    = cache.get(instance).getOrElse(Snapshot(0L, aggregate.initial))
    val current = formats.state match {
      case Left(evolve)  =>
        val entries = store.read(instance, content, base.version, Int.MaxValue)
        val events  = entries.flatMap(entry => Records.batch.decode(entry.text).events.map(formats.event.decode))
        Snapshot(base.version + entries.size, events.foldLeft(base.state)(evolve))
      case Right(format) =>
        val state = store.get(instance, Set(content)).get(content)
        state.fold(base)(s => if (s.version == base.version) base else Snapshot(s.version, format.decode(s.text)))
    }
    cache.put(instance, current)
  }

  /**
    * The command of `request`, sent to `instance`, with the id `as` if it has one, whose receipt is kept. `keep` gives what to write
    * for the commands that it schedules, if anything.
    */
  final private class Sending[E, A](
    instance: Partition,
    request: Sent[E, A],
    context: aggregate.Context,
    as: Option[CommandId[E]],
    keep: Vector[Deadline] -> Option[Map[Key, Change]]
  ) {
    import request.{command, id}

    /**
      * Decides the command on the state `cached`, if there is one, then on a newer one that another command has cached meanwhile, or
      * on the stored state, as long as it changes.
      */
    @tailrec def settle(cached: Option[Current]): Either[E, A] = attempt(cached) match {
      case Some(outcome) => outcome
      case None          => settle(cached.flatMap(old => cache.get(instance).filter(_.version > old.version)))
    }

    /**
      * Decides the command on `cached`, or on the stored state, which is `latest`, and saves what it changes, or returns `None` if that
      * isn't the stored state any more.
      */
    def attempt(cached: Option[Current], latest: => Current = readLatest(instance)): Option[Either[E, A]] =
      Decider.attempt(decideOn(cached.getOrElse(latest))) match {
        case Success((outcome, Some((after, changes)))) =>
          Try(write(changes)) match {
            case Success(true)  =>
              cache.put(instance, after): Unit
              Some(outcome)
            case Success(false) => readReceipt().map(firstOutcome(_, _))
            // The write may have been done even so, or done before.
            case Failure(error) => Some(firstOutcomeOrFail(error))
          }
        // Nothing is saved, so a decision on a cached state is checked here.
        case Success((outcome, None))                   =>
          cached.fold(Some(outcome)) { cached =>
            val stored = readLatest(instance)
            if (stored.version == cached.version) Some(outcome) else attempt(None, stored)
          }
        case Failure(error: InterruptedException)       => throw error
        // What fails on a cached state may not fail on the stored one.
        case Failure(error)                             => Option.when(cached.isEmpty)(firstOutcomeOrFail(error))
      }

    private def write(changes: Map[Key, Change]): Boolean = {
      // First, since a crash between the two must not leave an instance that isn't listed.
      if (changes.get(content).exists(kept => kept.expect.contains(0L) && kept.append.nonEmpty)) {
        val listing = Map(Records.ids -> Change(append = Vector(instance.id)), Records.lastId -> Change(put = Some(instance.id)))
        store.write(Records.directory(name), listing): Unit
      }
      store.write(instance, changes)
    }

    /**
      * The outcome of the command on `current`, with what it leaves and what to write, if anything.
      */
    private def decideOn(current: Current): (Either[E, A], Option[(Current, Map[Key, Change])]) = {
      val call                            = callOf(context, id)
      val (outcome, after, events, plans) = aggregate.run(current.state, call)(request.decide)
      if (isTest && outcome.isRight) checkInvariants(new Step(current.state, command, events, after, call))
      lazy val from                       = formats.context.encode(context)
      val schedule                        = keep(plans.map(d => Deadline(call.now.toEpochMilli + d.after.millis.max(0L), formats.command.encode(d.command), from)))
      // By reference, since equal states can still differ, such as maps in another order.
      val changed                         = events.nonEmpty || (after.asInstanceOf[AnyRef] ne current.state.asInstanceOf[AnyRef])
      val write                           = Option.when(changed || schedule.nonEmpty || as.nonEmpty) {
        val eventTexts   = events.map(formats.event.encode)
        // Encoded once for the history and all the views, and only if one needs it.
        lazy val batch   = Vector(Records.batch.encode(Batch(call.now.toEpochMilli, eventTexts)))
        val receipts     = as.map(as => receipt(as.text) -> Change(expect = Some(0L), put = Some(encodeReceipt(outcome, from))))
        val kept         = formats.state match {
          case Left(_)       => Change(append = if (events.isEmpty) Vector.empty else batch)
          case Right(format) => Change(put = Option.when(changed)(format.encode(after)))
        }
        val version      = current.version + kept.put.size + kept.append.size
        // As the background reads them, since a codec can read a value back as another one. A view that fails on them gets them, so that it
        // fails there, where it is logged and tried again.
        lazy val decoded = {
          val id = formats.id.decode(instance.id)
          eventTexts.map(text => (id, formats.event.decode(text)))
        }
        val deliveries   =
          if (events.isEmpty) Nil
          else
            folds.filter(view => Decider.attempt(decoded.exists(view.matches(_, call.now))).getOrElse(true)).map(_.task.delivery(batch)) ++
              jobs.map(_.delivery(eventTexts.map(event => Records.job.encode(Job(UUID.randomUUID().toString, event)))))
        // The tasks are in the order in which a test runs them.
        val changes      = VectorMap(content -> kept.copy(expect = Some(current.version))) ++ receipts ++ (schedule ++ deliveries).flatten
        (Snapshot(version, after), changes)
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

    private def readReceipt(): Option[(CommandId[E], String)] = as.flatMap { as =>
      val key = receipt(as.text)
      store.get(instance, Set(key)).get(key).map(receipt => (as, receipt.text))
    }

    /**
      * The first outcome of a command that fails now, if it was sent before with the same id, when the state was another one.
      * Otherwise it fails with `error`, even if the receipt can't be read.
      */
    private def firstOutcomeOrFail(error: Throwable): Either[E, A] =
      Try(readReceipt()).toOption.flatten.fold(throw error)(firstOutcome(_, _))

    /**
      * The outcome in the receipt `first`, which has the id `as` of this command, if it is that of the same one, or else a rejection.
      */
    private def firstOutcome(as: CommandId[E], first: String): Either[E, A] = {
      val kept   = Records.receipt.decode(first)
      val isSame = formats.command.decode(kept.command) == command && formats.context.decode(kept.context) == context
      // The outcome has the types of this command's, since it is the outcome of the same one.
      if (isSame) formats.outcomes(command).decode(kept.rejection, kept.outcome).asInstanceOf[Either[E, A]]
      else Left(as.reject(IdReuse(name, id.toString, as.text)))
    }
  }
}
