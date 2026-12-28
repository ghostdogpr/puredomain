package puredomain.runtime.internal

import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec
import scala.collection.immutable.SeqMap
import scala.concurrent.duration.*
import scala.util.{Failure, Success, Try}

import puredomain.{Decider, Request, Step}
import puredomain.internal.Call
import puredomain.runtime.{Formats, Store, StoreFailure}
import puredomain.runtime.Store.{Key, Row, Schedule}
import puredomain.runtime.internal.Cache.Instance
import puredomain.runtime.internal.Recipient.{Attempt, Members}
import puredomain.runtime.internal.Records.{Addition, Batch, Before, Content, Deadline, Job, Snapshot}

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
  private val additions    = new AtomicReference((version = 0L, tasks = List.empty[Addition]))
  private val additionsKey = Keys.additions(name)

  // Sends the commands that the instances schedule. It takes its turn before it reads them, since the command that runs
  // can schedule others.
  private val firing: Task =
    new Task(aggregate, List("scheduled", name))(
      id => s"A command scheduled by $name $id",
      // Any of the entries that aren't read may be the oldest, so this keeps the due time.
      _ => 0L
    )((turn, _) => fire(turn)) {
      override def lagGroups: Set[String]                       = Set(group, Keys.delays(name))
      override def run(store: Store, lease: Leases#Lease): Unit =
        queues.run(Set(lease.key.copy(group = formats.content)))(super.run(store, lease))
    }

  // What to write for the commands that the instance `id` schedules, if there are any.
  private def deliver(id: String)(deadlines: Vector[Deadline]): Write =
    deadlines.map(_.due).minOption.fold(Write.Nothing) { due =>
      firing.delivery(id, Keys.next(clock()), deadlines.map(Records.deadline.encode), Schedule.Wake(Task.delay(due - clock())))
    }

  def tasks: List[Task] = firing :: folds.map(_.task) ++ jobs.map(_.task)

  // Of its state, or of the head of its history.
  def keyOf(id: String): Key = Keys.of(formats.content, id)

  private def delayOf(id: String): Key = Keys.of(Keys.delays(name), id)

  private def guardOf(id: String): Key = Keys.of(Keys.guards(name), id)

  protected def guard(id: String): Write = Write(put = Map(guardOf(id) -> ""))

  protected def keysOf(id: String): Set[Key] = Set(keyOf(id))

  protected def decide[E, A](id: String, request: Sent[E, A], context: aggregate.Context, last: Option[Members]): Attempt[E, A] =
    Decider.attempt(member(request.id, id, isLatest = last.isEmpty, Instant.ofEpochMilli(clock()))) match {
      case Success(member) => new Attempt(List(member), Decider.attempt(member.send(request, context)))
      case Failure(error)  => new Attempt(Nil, Failure(error))
    }

  // Sends the first scheduled command that is due. If another write changes the instance or its deadlines meanwhile,
  // the task is released and runs again. A command that throws, or that can't be decoded, is due again after a lease,
  // so that the others of the instance don't wait for it.
  private def fire(turn: Task.Turn): Unit = {
    // Keeps since when the oldest command that failed is late, until none is left.
    def delays(deadlines: Vector[Deadline], failed: Option[Deadline]) =
      if (!deadlines.exists(_.isRetry)) Write(remove = turn.progress.deadlines.find(_.isRetry).map(_ => delayOf(turn.id)).toSet)
      else Write(schedule = SeqMap.from(failed.map(one => delayOf(turn.id) -> Schedule.Wake(Task.delay(one.due - clock())))))

    (turn.progress.deadlines ++ turn.entries.map(entry => Records.deadline.decode(entry.text))).sortBy(_.due) match {
      // If some entries aren't read yet, one of them may be due sooner.
      case first +: others if turn.isLast && first.due <= clock() =>
        try {
          val id      = formats.id.decode(turn.id)
          val command = formats.command.decode(first.command)
          val context = formats.context.decode(first.context)
          val request = aggregate.request(id, command)
          val attempt = decide(turn.id, request, context, last = None)
          // They stay with the task instead of being new entries for it.
          val waiting = others ++ attempt.members.flatMap(_.withdraw())
          val end     = turn.completion(waiting) ++ delays(waiting, None)
          if (new Sending(turn.id, request, context, None).save(attempt, end).isEmpty) turn.release()
        } catch {
          case error: StoreFailure         => throw error
          case error: Throwable if !isTest =>
            turn.running.proceed()
            background.log(s"The command ${first.command} scheduled by $name ${turn.id} failed. It is tried again in $lease.", error)
            val waiting = others :+ first.copy(due = clock() + lease.toMillis, isRetry = true)
            turn.finish(waiting, delays(waiting, Some(first))): Unit
        }
      case deadlines                                              => turn.finish(deadlines): Unit
    }
  }

  def callOf(context: aggregate.Context, id: aggregate.Id): Call[aggregate.Context, aggregate.Id] =
    new Call(context, id, Instant.ofEpochMilli(clock()))

  def state(id: aggregate.Id): aggregate.State = readLatest(encode(id)).state

  def delete(id: aggregate.Id): Unit = {
    val text = encode(id)
    queues.run(Set(keyOf(text)))(deleteAll(text))
  }

  // A deletion runs on the thread of the caller.
  private val deleting = new Running {
    def time: Long      = clock()
    def proceed(): Unit = if (Thread.interrupted()) throw new InterruptedException
  }

  // Starts again after each conflict, since the instance or its work has then changed. It reads each version before what
  // depends on it, so that a later change conflicts.
  @tailrec private def deleteAll(id: String): Unit = {
    val key     = keyOf(id)
    val saved   = readState(id, guardOf(id))
    val version = saved.get(key).fold(0L)(_.version)
    val recent  = additions.get.tasks
    folds.foreach(view => if (recent.exists(_.task == view.task.names)) view.fillAll(id, None, deleting) else view.foldAll(id, deleting))
    val firings = firing.peek(store, id, Task.All, deleting)
    // A runtime that still handles a job loses it here, so that it can't save the outcome of a command that nobody would
    // remove.
    val claims  = jobs.map(_.task.peek(store, id, Task.All, deleting)).map(turn => if (turn.entries.isEmpty) Some(turn) else turn.takeOver(lease))
    val isDone  = claims.forall(_.nonEmpty) && {
      val handlings   = claims.flatten
      val deadLetters = letters.of(name, id)
      val policyJobs  = handlings.flatMap(_.entries).map(entry => Records.job.decode(entry.text)) ++ deadLetters.map(_.letter.job)
      val outcomes    = outcomesOf(id) ++ policyJobs.flatMap(letters.outcomesOf)
      val content     =
        if (formats.evolution.isEmpty) {
          val rank = saved.get(key).flatMap(row => Content.in(row.text)).flatMap(_.rank)
          Write(remove = rank.map(Key(Keys.instances(name), _)).toSet)
        } else {
          val history  = Keys.history(name, id)
          val first    = store.list(history, None, isReversed = false, limit = 1).headOption.fold(version + 1)((at, _) => Keys.versionIn(at))
          val snapshot = Records.snapshot.encode(Snapshot(version + 1, None))
          Write(put = Map(snapshotOf(id) -> snapshot), remove = (first to version).map(at => Key(history, Keys.entry(at))).toSet)
        }
      val work        = (firings :: handlings).filter(_.claim.version > 0).map(_.completion()) ++ deadLetters.map(_.removal)
      val guard       = Write.change(guardOf(id), saved.get(guardOf(id)).fold(0L)(_.version), "")
      // The rows whose versions it checks stay, since other runtimes can have older ones.
      Write.all(reset(id, version) :: content :: guard :: Write(remove = outcomes + delayOf(id)) :: work).saveTo(store)
    }
    if (isDone) cache.put(id, Instance(version + 1, aggregate.initial, isNew = true)): Unit else deleteAll(id)
  }

  private def outcomesOf(id: String): Set[Key] = {
    val owner = Keys.ownerOf(name, id)
    Iterator
      .unfold(owner) { after =>
        val ids = store.list(Keys.Outcomes, Some(after), isReversed = false, Task.Most).map(_._1).filter(_.startsWith(owner))
        ids.lastOption.map((ids, _))
      }
      .flatten
      .map(Key(Keys.Outcomes, _))
      .toSet
  }

  // Leaves the instance without a state. A history then starts again after an entry without events.
  private def reset(id: String, version: Long): Write =
    if (formats.evolution.isEmpty) Write.change(keyOf(id), version, "")
    else append(id, version, Records.batch.encode(Batch(clock(), Vector.empty)))

  // Adds an entry to a history. Its head has the version of the last one.
  private def append(id: String, version: Long, batch: String): Write =
    Write.change(keyOf(id), version, id) ++ Write(put = Map(Key(Keys.history(name, id), Keys.entry(version + 1)) -> batch))

  private def remember(id: String, instance: Current): Current =
    if (interval.exists(instance.events >= _)) {
      saveSnapshot(id, instance)
      cache.put(id, instance.copy(events = 0))
    } else cache.put(id, instance)

  private def snapshotOf(id: String): Key = Keys.of(Keys.snapshots(name), id)

  private def snapshotIn(row: Row): Option[Current] = {
    val snapshot = Records.snapshot.decode(row.text)
    for {
      json  <- snapshot.state
      // It fails when the type of the state has changed too much. The whole history then gives the state.
      state <- Try(formats.state.decode(json)).toOption
    } yield Instance(snapshot.position, state)
  }

  private def saveSnapshot(id: String, instance: Current): Unit =
    if (background.isRunning && saves.add(id)) background.fork("puredomain-snapshot") { () =>
      val key = snapshotOf(id)
      try {
        val last = store.get(Set(key)).get(key)
        if (last.forall(row => Records.snapshot.decode(row.text).position <= instance.version)) {
          val text = Records.snapshot.encode(Snapshot(instance.version, Some(formats.state.encode(instance.state))))
          Write.change(key, last.fold(0L)(_.version), text).saveTo(store): Unit
        }
      } catch {
        case error: Throwable => background.log(s"Saving a snapshot of $name $id failed. It is tried again after more events.", error)
      } finally saves.remove(id): Unit
    }

  // Only decodes the stored state if it isn't the cached one.
  private def readLatest(id: String): Current = {
    val cached  = cache.get(id)
    def first   = Instance(0L, aggregate.initial, isNew = true)
    val current = formats.evolution match {
      case Some(evolution) =>
        val saved    = if (cached.isEmpty) store.get(Set(keyOf(id), snapshotOf(id))) else Map.empty[Key, Row]
        val base     = cached.orElse(saved.get(snapshotOf(id)).flatMap(snapshotIn)).getOrElse(first)
        val isLatest = cached.isEmpty && saved.get(keyOf(id)).fold(0L)(_.version) == base.version
        val entries  =
          if (isLatest) Vector.empty else store.list(Keys.history(name, id), Some(Keys.entry(base.version)), isReversed = false, Int.MaxValue)
        entries.foldLeft(base) {
          case (last, (at, row)) =>
            val events = Records.batch.decode(row.text).events
            if (events.isEmpty) Instance(Keys.versionIn(at), aggregate.initial, isNew = true)
            else
              Instance(
                Keys.versionIn(at),
                events.map(formats.event.decode).foldLeft(last.state)(evolution.evolve),
                last.events + events.size
              )
        }
      case None            =>
        // A cached state never needs the guard.
        val guard = Option.when(cached.isEmpty)(guardOf(id))
        val rows  = readState(id, guard.toList*)
        val saved = rows.getOrElse(keyOf(id), Row(0L, ""))
        cached.filter(_.version == saved.version).getOrElse {
          Content.in(saved.text).fold(first.copy(version = saved.version)) { content =>
            Instance(
              saved.version,
              formats.state.decode(content.json),
              rank = content.rank,
              guard = guard.flatMap(rows.get).fold(0L)(_.version)
            )
          }
        }
    }
    remember(id, current)
  }

  // Also reads the views that were added lately, at the same time. A write that expects this version then conflicts if one
  // of the views that it doesn't know has read the state since.
  private def readState(id: String, others: Key*): Map[Key, Row] = {
    val saved = store.get(Set(keyOf(id), additionsKey) ++ others)
    saved.get(additionsKey).foreach { row =>
      additions.updateAndGet(last => if (row.version > last.version) (row.version, Records.additions.decode(row.text)) else last): Unit
    }
    saved
  }

  def member(id: aggregate.Id, text: String, isLatest: Boolean, now: => Instant): Member =
    cache.get(text) match {
      case Some(cached) if !isLatest => new Member(id, text, cached, now, isRead = false)
      case _                         => new Member(id, text, readLatest(text), now, isRead = true)
    }

  // An instance while commands are decided on it, all at the time `now`. `isRead` tells whether its first state was read
  // for them, or is one that the runtime kept.
  final class Member(val id: aggregate.Id, at: String, first: Current, now: Instant, val isRead: Boolean) extends aggregate.RuntimeInstance {
    val key: Key               = keyOf(at)
    var state: aggregate.State = first.state
    private var events         = Vector.empty[aggregate.Event]
    private var deadlines      = Vector.empty[Deadline]
    private lazy val rank      = first.rank.getOrElse(Ranks.ofState(now.toEpochMilli, at))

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

    def renew(now: Instant): Member = new Member(id, at, cache.get(at).getOrElse(first), now, isRead = false)

    // The commands that it schedules, which it then doesn't save.
    def withdraw(): Vector[Deadline] = {
      val all = deadlines
      deadlines = Vector.empty
      all
    }

    def version: Long = first.version

    // A store can't check that a row is still missing. A state that is only in a table of the application could be deleted
    // meanwhile, which changes the guard.
    def check: Write =
      if (version > 0) Write(expect = Map(key -> version))
      else if (first.isNew) Write.Nothing
      else Write.change(guardOf(at), first.guard, "")

    // By reference, since two equal states can still differ, such as maps in another order.
    private def isChanged: Boolean = events.nonEmpty || (state.asInstanceOf[AnyRef] ne first.state.asInstanceOf[AnyRef])

    // Once its changes are saved.
    def keep(): Unit =
      remember(
        at,
        if (!isChanged) first
        else Instance(version + 1, state, first.events + events.size, rank = Option.when(formats.evolution.isEmpty)(rank))
      ): Unit

    def changesNothing: Boolean = !isChanged && deadlines.isEmpty

    // Unless it `isAlone`, a new instance that doesn't change is saved without a state, so that the others only change if it
    // is still new. A state that is only in a table of the application is then saved as it is.
    def changes(isAlone: Boolean): Write = {
      // Tests run the tasks in this order.
      val plans  = deliver(at)(deadlines)
      val extras = if (deadlines.isEmpty) plans else plans ++ guard(at)
      if (isChanged || (version == 0 && !isAlone && !first.isNew)) save(plans)
      else if (version > 0 || isAlone) check ++ extras
      else reset(at, version) ++ extras
    }

    private def save(plans: Write): Write = {
      val eventTexts   = events.map(formats.event.encode)
      val entry        = Keys.entry(version + 1)
      // Lazy, since they are only needed for a history or a view, and then shared by all of them.
      lazy val batch   = Records.batch.encode(Batch(now.toEpochMilli, eventTexts))
      lazy val whole   = {
        val before = Option.when(formats.evolution.isEmpty && !first.isNew)(Before(rank, formats.state.encode(first.state)))
        Records.batch.encode(Batch(now.toEpochMilli, eventTexts, before))
      }
      // Decoded again, since a codec can read an event back as a different one, and the views and the policies get the
      // decoded one.
      lazy val decoded = eventTexts.map(text => (text, Decider.attempt((formats.id.decode(at), formats.event.decode(text)))))

      // If the check fails, the event is delivered all the same, so that the failure is logged in the background.
      def textsFor(matches: ((aggregate.Id, aggregate.Event)) => Boolean): Iterator[String]^{matches} = decoded.iterator.collect {
        case (text, event) if event.flatMap(event => Decider.attempt(matches(event))).getOrElse(true) => text
      }

      // The one of a view that was removed since can stay there forever.
      val recent = additions.get.tasks.filter(one => folds.exists(_.task.names == one.task) || now.toEpochMilli - one.time < 2.hours.toMillis)

      val deliveries =
        // They get every change, so that they know which instances are new.
        recent.map(one => Task.delivery(one.task, at, entry, Vector(whole))) ++
          folds
            .filter(view => !recent.exists(_.task == view.task.names) && textsFor(view.matches(_, now)).nonEmpty)
            .map(_.task.delivery(at, entry, Vector(batch))) ++
          jobs.flatMap { policy =>
            val texts =
              textsFor(policy.matches).map(event => Records.job.encode(Job(UUID.randomUUID().toString, now.toEpochMilli, event))).toVector
            Option.when(texts.nonEmpty)(policy.task.delivery(at, entry, texts))
          }
      val content    =
        if (formats.evolution.isEmpty)
          Write.change(key, version, Content(Some(rank), at, formats.state.encode(state)).text) ++
            Write(put = if (first.rank.isEmpty) Map(Key(Keys.instances(name), rank) -> at) else Map.empty)
        else append(at, version, batch)
      Write.all(content :: plans :: deliveries)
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
