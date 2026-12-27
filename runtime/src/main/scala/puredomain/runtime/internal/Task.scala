package puredomain.runtime.internal

import scala.concurrent.duration.*

import puredomain.{Decider, Subscriber}
import puredomain.runtime.Store
import puredomain.runtime.Store.*
import puredomain.runtime.internal.Records.{Deadline, GiveUp, Progress}

// What a runtime does in the background for a key when its wake time comes.
private[runtime] trait Work {
  def describe: String -> String
  def run(store: Store, lease: Leases#Lease): Unit
}

// The background work of a view, a policy or the deadlines, for one aggregate. Each instance has a stream of entries to
// process, and a key with the progress in this stream, whose wake time says when to continue.
//
// A turn processes at most `limit` entries. A task that reads streams that it doesn't own, such as the histories of the
// instances, gives their name as `shared`, and never adds or removes entries. `part` is what it works for, and `timeOf`
// reads when an entry was due.
private[runtime] class Task(val part: Decider | Subscriber, names: List[String], private val limit: Int, shared: Option[String] = None)(
  val describe: String -> String,
  private val timeOf: String -> Long
)(body: Task.Turn -> Unit)
  extends Work {
  // The names of its keys sort after those of the state and of the history, so that a store that writes keys in order
  // finds early that the instance has changed.
  val name: String       = Records.name("task", names*)
  private val streams    = shared.getOrElse(Records.name("stream", names*))
  private val ownsStream = shared.isEmpty

  // The changes that wake the task for the instance `id`, and add `entries` to its stream unless it is a shared one. If
  // a turn is running, it sees the new entries when it ends.
  def delivery(id: String, entries: Vector[String], wake: Wake = Wake.Start): Map[Key, Change] =
    Map(Key(name, id) -> Change(wake = Some(wake))) ++ Option.when(ownsStream)(Key(streams, id) -> Change(append = entries))

  def run(store: Store, lease: Leases#Lease): Unit = turn(store, lease.accept(), lease).foreach(body)

  // `lease` is the one of the work that runs, which isn't always this task.
  def turn(store: Store, claim: Claim, lease: Leases#Lease): Option[Task.Turn] = {
    val progress = claim.value.text.fold(Progress(0L))(Records.progress.decode)
    // Reads one more, to know whether there are others.
    val entries  = store.read(Key(streams, claim.key.id), progress.position, limit + 1)
    lease.proceed()
    // If only later entries are left, another runtime has completed and removed the next one, so it has the task now.
    Option.when(entries.headOption.forall(_.position == progress.position + 1))(new Task.Turn(this, store, claim, lease, progress, entries))
  }
}

private[runtime] object Task {
  // How many entries a view or the deadlines process at once.
  val Most = 100

  // Limited to what a FiniteDuration can hold, about 292 years. A task that wakes too soon waits again.
  def delay(millis: Long): FiniteDuration = {
    val limit = Long.MaxValue.nanos.toMillis
    millis.max(-limit).min(limit).millis
  }

  // The work that a task does for one claim, on the first entries that it hasn't completed. Each of its writes
  // conflicts once another runtime has taken the task. `next` has one entry more than `entries` if there are others.
  final class Turn(task: Task, store: Store, val claim: Claim, val lease: Leases#Lease, val progress: Progress, next: Vector[Entry]) {
    val entries: Vector[Entry]      = next.take(task.limit)
    private val rest: Option[Entry] = next.lift(task.limit)
    def isLast: Boolean             = rest.isEmpty
    def id: String                  = claim.key.id
    private val position: Long      = entries.lastOption.fold(progress.position)(_.position)

    // Completes `entries`, then continues at once if `rest` comes after them, or else with the first of `deadlines`.
    // Without `rest`, it conflicts if entries were added after the last ones.
    def completion(deadlines: Vector[Deadline], rest: Option[Entry] = this.rest): Map[Key, Change] = {
      val wake = rest match {
        // The clock of the node that emitted an event can be ahead.
        case Some(entry) => Wake.Set(Some(Task.delay((task.timeOf(entry.text) - lease.time).min(0L))))
        case None        =>
          deadlines.minByOption(_.due).map(first => Task.delay(first.due - lease.time)) match {
            // A command that failed is still late.
            case Some(delay) if deadlines.exists(_.isRetry) => Wake.Postpone(delay.max(Duration.Zero))
            case delay                                      => Wake.Set(delay)
          }
      }
      val end  = Change(expect = Option.when(rest.isEmpty)(position), trim = Option.when(task.ownsStream && entries.nonEmpty)(position))
      // An empty change would still lock the stream in some stores.
      Option.when(end != Change())(Key(task.streams, id) -> end).toMap + save(Progress(position, deadlines = deadlines), wake)
    }

    // If entries were added meanwhile, it continues at once with them. Returns false if another runtime has taken the
    // task, or if a key of `others` doesn't have the expected version.
    def finish(
      deadlines: Vector[Deadline] = Vector.empty,
      others: Map[Key, Change] = Map.empty,
      remove: Option[String] = None
    ): Boolean =
      store.write(others ++ completion(deadlines), remove) || isLast && {
        lease.proceed()
        val added = store.read(Key(task.streams, id), position, 1).headOption
        added.nonEmpty && store.write(others ++ completion(deadlines, added), remove)
      }

    def giveUp(attempts: Int, error: String): Option[Turn] = {
      val nextProgress = progress.copy(failures = 0, giveUp = Some(GiveUp(attempts, error)))
      lease.put(claim, Records.progress.encode(nextProgress)).map(new Turn(task, store, _, lease, nextProgress, next))
    }

    def retry(delay: FiniteDuration): Unit =
      store.write(Map(save(progress.copy(failures = progress.failures + 1), Wake.Postpone(delay)))): Unit

    // Completes nothing, so that the task can be taken again at once.
    def release(): Boolean = store.write(Map(save(progress, Wake.Postpone(Duration.Zero))))

    private def save(progress: Progress, wake: Wake): (Key, Change) =
      claim.key -> Change(expect = Some(claim.value.version), put = Some(Records.progress.encode(progress)), wake = Some(wake))
  }
}
