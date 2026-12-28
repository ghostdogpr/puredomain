package puredomain.runtime.internal

import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec
import scala.concurrent.duration.*
import scala.util.{Failure, Success, Try}

import puredomain.{Decider, Request, Step}
import puredomain.internal.Call
import puredomain.runtime.{Formats, Store, StoreFailure}
import puredomain.runtime.Store.*
import puredomain.runtime.internal.Cache.Instance
import puredomain.runtime.internal.Recipient.{Attempt, Members}
import puredomain.runtime.internal.Records.{Addition, Batch, Deadline, Job, Snapshot}

// Decides the commands and answers the queries of one aggregate, on states that it caches or loads. `folds` and `jobs`
// do the work of the views and of the policies that read its events.
final private[puredomain] class Instances[D <: Decider](val aggregate: D)(
  store: Store,
  protected val formats: Formats.Aggregate[aggregate.Context, aggregate.Id, aggregate.State, aggregate.Event, aggregate.AnyCommand],
  folds: List[ViewValues[?, ?]#Reader[aggregate.Id, aggregate.State, aggregate.Event]],
  jobs: List[Jobs[aggregate.Id, aggregate.Event]],
  letters: DeadLetters,
  background: Background,
  queues: Queues,
  clock: () -> Long,
  lease: FiniteDuration,
  isTest: Boolean
) extends Recipient(store, queues) {
  private type Current = Instance[aggregate.State]

  private val cache = new Cache[String, aggregate.State]

  // A test saves no snapshot.
  private val interval = formats.evolution.filterNot(_ => isTest).map(_.snapshotEvery)

  // The instances whose snapshot is being saved, each by one thread at a time.
  private val saves = ConcurrentHashMap.newKeySet[String]

  // The views that were added lately, as of the last state that this runtime has read, with the version of their key.
  private val additions = new AtomicReference((version = 0L, tasks = List.empty[Addition]))

  // Sends the commands that the instances schedule. It takes its turn before it reads them, since the command that runs
  // can schedule others.
  private val firing: Task =
    new Task(aggregate, List("scheduled", name), Task.Most)(
      id => s"A command scheduled by $name $id",
      // Any of the entries that aren't read may be the oldest, so this keeps the due time.
      _ => 0L
    )((turn, _) => fire(turn)) {
      override def run(store: Store, lease: Leases#Lease): Unit =
        queues.run(Set(Key(formats.content, lease.key.id)))(super.run(store, lease))
    }

  // What to write for the commands that the instance `id` schedules, if there are any.
  private def deliver(id: String)(deadlines: Vector[Deadline]): Option[Map[Key, Change]] =
    deadlines.minByOption(_.due).map { first =>
      firing.delivery(id, deadlines.map(Records.deadline.encode), Wake.Advance(Task.delay(first.due - clock())))
    }

  def tasks: List[Task] = firing :: folds.map(_.task) ++ jobs.map(_.task)

  def keyOf(id: aggregate.Id): Key = Key(formats.content, formats.id.encode(id))

  protected def show(id: aggregate.Id): String = id.toString

  protected def keysOf(id: String): Set[Key] = Set(Key(formats.content, id))

  protected def decide[E, A](id: String, request: Sent[E, A], context: aggregate.Context, last: Option[Members]): Attempt[E, A] =
    Decider.attempt(member(request.id, Key(formats.content, id), isLatest = last.isEmpty, Instant.ofEpochMilli(clock()))) match {
      case Success(member) => new Attempt(List(member), Decider.attempt(member.send(request, context)))
      case Failure(error)  => new Attempt(Nil, Failure(error))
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
          val request = aggregate.request(id, command)
          val attempt = decide(turn.id, request, context, last = None)
          val waiting = others ++ attempt.members.flatMap(_.deadlines)
          if (new Sending(turn.id, request, context, None).save(attempt, turn.completion(waiting)).isEmpty) turn.release(): Unit
        } catch {
          case error: StoreFailure         => throw error
          case error: Throwable if !isTest =>
            turn.running.proceed()
            background.log(s"The command ${first.command} scheduled by $name ${turn.id} failed. It is tried again in $lease.", error)
            turn.finish(others :+ first.copy(due = clock() + lease.toMillis, isRetry = true)): Unit
        }
      case deadlines                                              => turn.finish(deadlines): Unit
    }

  def callOf(context: aggregate.Context, id: aggregate.Id): Call[aggregate.Context, aggregate.Id] =
    new Call(context, id, Instant.ofEpochMilli(clock()))

  def state(id: aggregate.Id): aggregate.State = readLatest(keyOf(id)).state

  def delete(id: aggregate.Id): Unit = {
    val key = keyOf(id)
    queues.run(Set(key))(deleteAll(key))
  }

  // A deletion runs on the thread of the caller.
  private val deleting = new Running {
    def time: Long      = clock()
    def proceed(): Unit = if (Thread.interrupted()) throw new InterruptedException
  }

  // Starts again after each conflict, since the instance or its work has then changed. It reads each version before what
  // depends on it, so that a later change conflicts.
  @tailrec private def deleteAll(key: Key): Unit = {
    val version     = readState(key).version
    val recent      = additions.get.tasks
    folds.foreach(view => if (recent.exists(_.task == view.task.name)) view.fillAll(key.id, None, deleting) else view.foldAll(key.id, deleting))
    val firings     = firing.peek(store, key.id, Task.All, deleting)
    val handlings   = jobs.map(_.task.peek(store, key.id, Task.All, deleting))
    val drops       = (firings :: handlings).flatMap(_.completion(Vector.empty, None))
    val deadLetters = letters.of(name, key.id)
    val policyJobs  = handlings.flatMap(_.entries).map(entry => Records.job.decode(entry.text)) ++ deadLetters.map(_.letter.job)
    // The keys stay with their versions, since other runtimes can have an older state in their caches or save it later.
    val deletion    =
      if (formats.evolution.isEmpty) List(key -> Change(expect = Some(version), clear = true))
      else {
        val history  = append(key, version, Vector(Records.batch.encode(Batch(clock(), Vector.empty)))).copy(trim = Some(version))
        val snapshot = Change(put = Some(Records.snapshot.encode(Snapshot(version + 1, None))))
        List(key -> history, snapshotOf(key.id) -> snapshot)
      }
    val receipts    = Records.receiptsOf(name, key.id) :: policyJobs.map(Records.receiptsOf(_))
    if (store.write((deletion ::: drops ::: deadLetters.map(_.removal)).toMap, receipts.toSet))
      cache.put(key.id, Instance(version + 1, aggregate.initial, isNew = true)): Unit
    else deleteAll(key)
  }

  // The first entry of a history gives it its rank, with which a rebuild finds it.
  private def append(history: Key, version: Long, batch: Vector[String]): Change =
    Change(expect = Some(version), append = batch, rank = Option.when(version == 0)(Rank(Ranks.ofHistory(history.id), None)))

  private def remember(id: String, instance: Current): Current =
    if (interval.exists(instance.events >= _)) {
      saveSnapshot(id, instance)
      cache.put(id, instance.copy(events = 0))
    } else cache.put(id, instance)

  private def snapshotOf(id: String): Key = Key(Records.snapshots(name), id)

  private def readSnapshot(id: String): Option[Current] = {
    val key = snapshotOf(id)
    for {
      text    <- store.get(Set(key)).get(key).flatMap(_.text)
      snapshot = Records.snapshot.decode(text)
      json    <- snapshot.state
      // It fails when the type of the state has changed too much. The whole history then gives the state.
      state   <- Try(formats.state.decode(json)).toOption
    } yield Instance(snapshot.position, state)
  }

  private def saveSnapshot(id: String, instance: Current): Unit =
    if (background.isRunning && saves.add(id)) background.fork("puredomain-snapshot") { () =>
      val key = snapshotOf(id)
      try {
        val last = store.get(Set(key)).get(key)
        if (last.flatMap(_.text).forall(Records.snapshot.decode(_).position <= instance.version)) {
          val text = Records.snapshot.encode(Snapshot(instance.version, Some(formats.state.encode(instance.state))))
          store.write(Map(key -> Change(expect = Some(last.fold(0L)(_.version)), put = Some(text)))): Unit
        }
      } catch {
        case error: Throwable => background.log(s"Saving a snapshot of $name $id failed. It is tried again after more events.", error)
      } finally saves.remove(id): Unit
    }

  // Only decodes the stored state if it isn't the cached one.
  private def readLatest(key: Key): Current = {
    val cached  = cache.get(key.id)
    def first   = Instance(0L, aggregate.initial)
    val current = formats.evolution match {
      case Some(evolution) =>
        val base = cached.orElse(readSnapshot(key.id)).getOrElse(first)
        store.read(key, base.version, Int.MaxValue).foldLeft(base) { (last, entry) =>
          val events = Records.batch.decode(entry.text).events
          if (events.isEmpty) Instance(entry.position, aggregate.initial)
          else last.copy(entry.position, events.map(formats.event.decode).foldLeft(last.state)(evolution.evolve), last.events + events.size)
        }
      case None            =>
        val saved = readState(key)
        cached
          .filter(_.version == saved.version)
          .getOrElse(Instance(saved.version, saved.text.fold(aggregate.initial)(formats.state.decode), isNew = saved.text.isEmpty))
    }
    remember(key.id, current)
  }

  // Also reads the views that were added lately, at the same time. A write that expects this version then conflicts if one
  // of the views that it doesn't know has read the state since.
  private def readState(key: Key): Value = {
    val at    = Records.additionsOf(formats.name)
    val saved = store.get(Set(key, at))
    saved.get(at).foreach { value =>
      additions
        .updateAndGet(last => if (value.version > last.version) (value.version, value.text.fold(Nil)(Records.additions.decode)) else last): Unit
    }
    saved.getOrElse(key, Value(0L, None))
  }

  def member(id: aggregate.Id, key: Key, isLatest: Boolean, now: => Instant): Member =
    cache.get(key.id) match {
      case Some(cached) if !isLatest => new Member(id, key, cached, now, isRead = false)
      case _                         => new Member(id, key, readLatest(key), now, isRead = true)
    }

  // An instance while commands are decided on it, all at the time `now`. `isRead` tells whether its first state was read
  // for them, or is one that the runtime kept.
  final class Member(val id: aggregate.Id, val key: Key, first: Current, now: Instant, val isRead: Boolean) extends aggregate.RuntimeInstance {
    var state: aggregate.State      = first.state
    private var events              = Vector.empty[aggregate.Event]
    var deadlines: Vector[Deadline] = Vector.empty

    def send[E, A](request: Request[?, E, A] { val aggregate: Instances.this.aggregate.type }, context: aggregate.Context): Either[E, A] = {
      val call                           = new Call(context, id, now)
      val (outcome, after, added, plans) = aggregate.run(state, call)(request.decision.decide)
      if (isTest && outcome.isRight) checkInvariants(new Step(state, request.command, added, after, call))
      lazy val from                      = formats.context.encode(context)
      deadlines ++= plans.map(d => Deadline(now.toEpochMilli + d.after.millis.max(0L), formats.command.encode(d.command), from))
      state = after
      events ++= added
      outcome
    }

    def renew(now: Instant): Member = new Member(id, key, cache.get(key.id).getOrElse(first), now, isRead = false)

    def version: Long        = first.version
    def check: (Key, Change) = key -> Change(expect = Some(version))

    // By reference, since two equal states can still differ, such as maps in another order.
    private def isChanged: Boolean = events.nonEmpty || (state.asInstanceOf[AnyRef] ne first.state.asInstanceOf[AnyRef])

    // Once its changes are saved, which adds one value or one entry to its key.
    def keep(): Unit = remember(key.id, if (isChanged) Instance(version + 1, state, first.events + events.size) else first): Unit

    def changesNothing: Boolean = !isChanged && deadlines.isEmpty

    def changes: List[(Key, Change)] = {
      val eventTexts   = events.map(formats.event.encode)
      // Lazy, since they are only needed for a history or a view, and then shared by all of them.
      lazy val batch   = Vector(Records.batch.encode(Batch(now.toEpochMilli, eventTexts)))
      lazy val whole   = {
        val before = Option.when(formats.evolution.isEmpty && !first.isNew)(formats.state.encode(first.state))
        Vector(Records.batch.encode(Batch(now.toEpochMilli, eventTexts, before)))
      }
      // Decoded again, since a codec can read an event back as a different one, and the views and the policies get the
      // decoded one.
      lazy val decoded = eventTexts.map(text => (text, Decider.attempt((formats.id.decode(key.id), formats.event.decode(text)))))

      // If the check fails, the event is delivered all the same, so that the failure is logged in the background.
      def textsFor(matches: ((aggregate.Id, aggregate.Event)) => Boolean): Iterator[String]^{matches} = decoded.iterator.collect {
        case (text, event) if event.flatMap(event => Decider.attempt(matches(event))).getOrElse(true) => text
      }

      // The one of a view that was removed since can stay there forever.
      val recent = additions.get.tasks.filter(one => folds.exists(_.task.name == one.task) || now.toEpochMilli - one.time < 2.hours.toMillis)

      val deliveries =
        if (!isChanged) Nil
        else
          // They get every change, so that they know which instances are new.
          recent.map(_.delivery(key.id, whole)) ++
            folds
              .filter(view => !recent.exists(_.task == view.task.name) && textsFor(view.matches(_, now)).nonEmpty)
              .map(_.task.delivery(key.id, batch)) ++
            jobs.flatMap { policy =>
              val entries =
                textsFor(policy.matches).map(event => Records.job.encode(Job(UUID.randomUUID().toString, now.toEpochMilli, event))).toVector
              Option.when(entries.nonEmpty)(policy.task.delivery(key.id, entries))
            }
      val change     =
        if (formats.evolution.isEmpty) {
          val rank = Option.when(isChanged && (first.isNew || version == 0))(Rank(Ranks.ofState(now.toEpochMilli, key.id), None))
          Change(expect = Some(version), put = Option.when(isChanged)(formats.state.encode(state)), rank = rank)
        } else if (events.isEmpty) Change(expect = Some(version))
        else append(key, version, batch)
      // Tests run the tasks in this order.
      (key -> change) :: (deliver(key.id)(deadlines).toList ::: deliveries).flatten
    }

    private def checkInvariants(step: aggregate.AnyStep): Unit =
      aggregate.brokenInvariants(Right(step)).foreach { (rules, cause) =>
        val caller = Some(step.context).filterNot(_ == ()).fold("")(c => s" from $c")
        throw new AssertionError(
          s"$name ${step.id} broke $rules with ${step.command}$caller:\n  before: ${step.before}\n  after:  ${step.after}",
          cause.orNull
        )
      }
  }
}
