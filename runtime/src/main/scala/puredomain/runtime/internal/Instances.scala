package puredomain.runtime.internal

import java.time.Instant
import java.util.UUID

import scala.annotation.tailrec
import scala.collection.immutable.VectorMap
import scala.concurrent.duration.*
import scala.util.{Failure, Success, Try}

import puredomain.{Call, Decider, Request, Step}
import puredomain.runtime.{Formats, IdReuse, Json, Store, StoreFailure}
import puredomain.runtime.Store.*
import puredomain.runtime.internal.Cache.Snapshot
import puredomain.runtime.internal.Records.{Batch, Deadline, Job, Receipt}

// Decides the commands and answers the queries of one aggregate, on states that it caches or loads. `folds` and `jobs`
// are the tasks of the views and of the policies that read its events.
final private[puredomain] class Instances[D <: Decider](val aggregate: D)(
  store: Store,
  formats: Formats.Aggregate[aggregate.Context, aggregate.Id, aggregate.State, aggregate.Event, aggregate.AnyCommand],
  folds: List[ViewValues[?, ?]#Reader[aggregate.Id, aggregate.Event]],
  jobs: List[Task],
  background: Background,
  clock: () -> Long,
  lease: FiniteDuration,
  isTest: Boolean
) {
  private type Current    = Snapshot[aggregate.State]
  private type Sent[E, A] = Request[?, E, A] { val aggregate: Instances.this.aggregate.type }

  private val cache = new Cache[String, aggregate.State]

  // The key of the state, or of the history of an event-sourced instance. A store that writes keys in order writes it
  // before the directory and the receipts, so it finds early that the instance has changed, with nothing to undo.
  private val content: String = if (formats.state.isLeft) Records.history(formats.name) else Records.states(formats.name)

  def name: String = formats.name

  private val directory = Records.directory(name)

  // Sends the commands that the instances schedule.
  private val firing: Task =
    new Task(List("scheduled", name), runsApart = false)(id => s"A command scheduled by $name $id")(fire)

  // What to write for the commands that the instance `id` schedules, if there are any.
  private def deliver(id: String)(deadlines: Vector[Deadline]): Option[Map[Key, Change]] =
    delayTo(deadlines).map(delay => firing.delivery(id, deadlines.map(Records.deadline.encode), Wake.Advance(delay)))

  def tasks: List[Task] = firing :: folds.map(_.task) ++ jobs

  def receiptOf(id: aggregate.Id, as: String): Key = receipt(formats.id.encode(id), as)

  private def receipt(instance: String, as: String): Key = Key(Records.name("receipt", name, as), instance)

  def send[E, A](request: Sent[E, A], context: aggregate.Context, as: Option[CommandId[E]]): Either[E, A] = {
    val instance = formats.id.encode(request.id)
    new Sending(instance, request, context, as, deliver(instance)).settle(cache.get(instance))
  }

  // Sends the first scheduled command that is due. If another write changes the instance or its deadlines meanwhile,
  // the task is released and runs again. A command that throws, or that can't be decoded, is due again after a lease,
  // so that the others of the instance don't wait for it.
  private def fire(turn: Task.Turn): Unit =
    (turn.progress.deadlines ++ turn.entries.map(entry => Records.deadline.decode(entry.text))).sortBy(_.due) match {
      // If some entries aren't read yet, one of them may be due sooner.
      case first +: others if turn.isLast && first.due <= clock() =>
        try {
          val id      = formats.id.decode(turn.id)
          val command = formats.command.decode(first.command)
          val context = formats.context.decode(first.context)
          val sending = new Sending(turn.id, aggregate.request(id, command), context, None, added => Some(waitFor(turn, others ++ added)))
          if (sending.attempt(None).isEmpty) turn.release(): Unit
        } catch {
          case error: StoreFailure         => throw error
          case error: Throwable if !isTest =>
            background.proceed()
            background.log(s"The command ${first.command} scheduled by $name ${turn.id} failed. It is tried again in $lease.", error)
            finish(turn, others :+ first.copy(due = clock() + lease.toMillis))
        }
      case deadlines                                              => finish(turn, deadlines)
    }

  private def finish(turn: Task.Turn, deadlines: Vector[Deadline]): Unit = turn.finish(deadlines, delayTo(deadlines)): Unit

  private def waitFor(turn: Task.Turn, deadlines: Vector[Deadline]): Map[Key, Change] = turn.completion(deadlines, delayTo(deadlines))

  private def delayTo(deadlines: Vector[Deadline]): Option[FiniteDuration] =
    deadlines.minByOption(_.due).map(first => Task.delay(first.due - clock()))

  def callOf(context: aggregate.Context, id: aggregate.Id): Call[aggregate.Context, aggregate.Id] =
    new Call(context, id, Instant.ofEpochMilli(clock()))

  def state(id: aggregate.Id): aggregate.State = readLatest(formats.id.encode(id)).state

  // Only decodes the stored state if it isn't the cached one.
  private def readLatest(instance: String): Current = {
    val key     = Key(content, instance)
    val cached  = cache.get(instance)
    val base    = cached.getOrElse(Snapshot(0L, aggregate.initial))
    val current = formats.state match {
      case Left(evolve)  =>
        val entries = store.read(key, base.version, Int.MaxValue)
        val events  = entries.flatMap(entry => Records.batch.decode(entry.text).events.map(formats.event.decode))
        Snapshot(base.version + entries.size, events.foldLeft(base.state)(evolve))
      case Right(format) =>
        store.get(Set(key)).get(key).filterNot(state => cached.exists(_.version == state.version)).fold(base) { state =>
          Snapshot(state.version, state.text.fold(aggregate.initial)(format.decode))
        }
    }
    cache.put(instance, current)
  }

  // Sends one command to `instance`, and keeps a receipt if the command has an id. `keep` gives what to write for the
  // commands that it schedules, if anything.
  final private class Sending[E, A](
    instance: String,
    request: Sent[E, A],
    context: aggregate.Context,
    as: Option[CommandId[E]],
    keep: Vector[Deadline] -> Option[Map[Key, Change]]
  ) {
    import request.{command, id}

    // Decides the command on the cached state if there is one, and again as long as the instance changes before the
    // outcome is saved. It then uses a newer cached state if there is one, and the stored state otherwise.
    @tailrec def settle(cached: Option[Current]): Either[E, A] = attempt(cached) match {
      case Some(outcome) => outcome
      case None          =>
        checkSender()
        settle(cached.flatMap(old => cache.get(instance).filter(_.version > old.version)))
    }

    // Returns None if the command must be decided again, after a conflict or a failure on a cached state.
    def attempt(cached: Option[Current], latest: => Current = readLatest(instance)): Option[Either[E, A]] =
      Decider.attempt(decideOn(cached.getOrElse(latest))) match {
        case Success((outcome, Some((after, changes)))) =>
          Try(store.write(changes)) match {
            case Success(true)  =>
              cache.put(instance, after): Unit
              Some(outcome)
            case Success(false) => readReceipt().map(firstOutcome(_, _))
            // The write may have been done all the same, or an earlier send may have saved an outcome.
            case Failure(error) => Some(firstOutcomeOrFail(error))
          }
        // There is nothing to write, so no conflict tells that the cached state is old.
        case Success((outcome, None))                   =>
          cached.fold(Some(outcome)) { cached =>
            val stored = readLatest(instance)
            if (stored.version == cached.version) Some(outcome) else attempt(None, stored)
          }
        case Failure(error: InterruptedException)       => throw error
        // A failure on a cached state may not happen on the stored one.
        case Failure(error)                             => Option.when(cached.isEmpty)(firstOutcomeOrFail(error))
      }

    // Returns the outcome with the new state and what to write, if anything.
    private def decideOn(current: Current): (Either[E, A], Option[(Current, Map[Key, Change])]) = {
      val call                            = callOf(context, id)
      val (outcome, after, events, plans) = aggregate.run(current.state, call)(request.decide)
      if (isTest && outcome.isRight) checkInvariants(new Step(current.state, command, events, after, call))
      lazy val from                       = formats.context.encode(context)
      val schedule                        = keep(plans.map(d => Deadline(call.now.toEpochMilli + d.after.millis.max(0L), formats.command.encode(d.command), from)))
      // By reference, since two equal states can still differ, such as maps in another order.
      val changed                         = events.nonEmpty || (after.asInstanceOf[AnyRef] ne current.state.asInstanceOf[AnyRef])
      val write                           = Option.when(changed || schedule.nonEmpty || as.nonEmpty) {
        val eventTexts   = events.map(formats.event.encode)
        // Lazy, since it is only needed for a history or a view, and then shared by all of them.
        lazy val batch   = Vector(Records.batch.encode(Batch(call.now.toEpochMilli, eventTexts)))
        val receipts     = as.map(as => receipt(instance, as.text) -> Change(expect = Some(0L), put = Some(encodeReceipt(outcome, from))))
        val kept         = formats.state match {
          case Left(_)       => Change(append = if (events.isEmpty) Vector.empty else batch)
          case Right(format) => Change(put = Option.when(changed)(format.encode(after)))
        }
        // Lists a new instance, so that a rebuild finds its history.
        val listing      =
          if (current.version > 0 || kept.append.isEmpty) Map.empty
          else Map(directory -> Change(append = Vector(instance)))
        val version      = current.version + kept.put.size + kept.append.size
        // Decoded again, since a codec can read an event back as a different one, and a view gets the decoded one. If
        // this fails, the view gets the events all the same, so that the failure is logged in the background.
        lazy val decoded = {
          val id = formats.id.decode(instance)
          eventTexts.map(text => (id, formats.event.decode(text)))
        }
        val deliveries   =
          if (events.isEmpty) Nil
          else
            folds.filter(view => Decider.attempt(decoded.exists(view.matches(_, call.now))).getOrElse(true)).map(_.task.delivery(instance, batch)) ++
              jobs.map(_.delivery(instance, eventTexts.map(event => Records.job.encode(Job(UUID.randomUUID().toString, event)))))
        // Tests run the tasks in this order.
        val changes      =
          VectorMap(Key(content, instance) -> kept.copy(expect = Some(current.version))) ++ listing ++ receipts ++ (schedule ++ deliveries).flatten
        (Snapshot(version, after), whileClaimed(changes))
      }
      (outcome, write)
    }

    private def sender: Option[Claim] = as.flatMap(_.sender)

    // The command can also wake the task that sends it.
    private def whileClaimed(changes: Map[Key, Change]): Map[Key, Change] = sender.fold(changes) { claim =>
      changes.updatedWith(claim.key)(change => Some(change.getOrElse(Change()).copy(expect = Some(claim.value.version))))
    }

    private def checkSender(): Unit = sender.foreach { claim =>
      if (!store.get(Set(claim.key)).get(claim.key).exists(_.version == claim.value.version))
        throw StoreFailure(new IllegalStateException("Another runtime has taken the task that sends this command."))
    }

    private def checkInvariants(step: aggregate.AnyStep): Unit =
      aggregate.brokenInvariants(Right(step)).foreach { (rules, cause) =>
        val caller = Some(context).filterNot(_ == ()).fold("")(c => s" from $c")
        throw new AssertionError(s"$name $id broke $rules with $command$caller:\n  before: ${step.before}\n  after:  ${step.after}", cause.orNull)
      }

    private def encodeReceipt(outcome: Either[E, A], from: String): String = {
      val (rejection, value) = formats.outcomes(command).encode(outcome)
      Records.receipt.encode(Receipt(formats.command.encode(command), from, rejection, value))
    }

    private def readReceipt(): Option[(CommandId[E], String)] = as.flatMap { as =>
      val key = receipt(instance, as.text)
      store.get(Set(key)).get(key).flatMap(_.text).map((as, _))
    }

    // Sending a command again can fail because the state has changed since. The outcome of the first send is then in
    // the receipt. Otherwise it throws `error`, even if reading the receipt fails too.
    private def firstOutcomeOrFail(error: Throwable): Either[E, A] =
      Try(readReceipt()).toOption.flatten.fold(throw error)(firstOutcome(_, _))

    // The outcome in the receipt, or a rejection if the receipt is the one of another command.
    private def firstOutcome(as: CommandId[E], first: String): Either[E, A] = {
      val kept   = Records.receipt.decode(first)
      val isSame = isText(kept.command, formats.command, command) && isText(kept.context, formats.context, context)
      // The receipt is that of the same command, so its outcome has the types of this one.
      if (isSame) formats.outcomes(command).decode(kept.rejection, kept.outcome).asInstanceOf[Either[E, A]]
      else Left(as.reject(IdReuse(name, id.toString, as.text)))
    }

    // Compares the texts too, since a codec can read a value back as a different one.
    private def isText[B](text: String, format: Json[B], value: B): Boolean =
      Try(format.encode(value)).toOption.contains(text) || format.decode(text) == value
  }
}
