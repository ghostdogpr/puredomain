package puredomain.runtime.internal

import scala.concurrent.duration.*

import puredomain.runtime.Store
import puredomain.runtime.Store.*
import puredomain.runtime.internal.Records.{Deadline, GiveUp, Progress}

// What a runtime does in the background for a key when its wake time comes. The work that can take long `runsApart`, on
// its own thread.
private[runtime] trait Work {
  def runsApart: Boolean
  def describe: String -> String
  def run(store: Store, claim: Claim, background: Background): Unit
}

// The background work of a view, a policy or the deadlines, for one aggregate. Each instance has a stream of entries to
// process, and a key with the progress in this stream, whose wake time says when to continue.
//
// A task that `runsApart` processes one entry at a time. A task that reads streams that it doesn't own, such as the
// histories of the instances, gives their name as `shared`, and never adds or removes entries.
private[runtime] class Task(names: List[String], val runsApart: Boolean, shared: Option[String] = None)(val describe: String -> String)(
  body: Task.Turn -> Unit
) extends Work {
  // The names of its keys sort after those of the state and of the history, so that a store that writes keys in order
  // finds early that the instance has changed.
  val name: String       = Records.name("task", names*)
  private val streams    = shared.getOrElse(Records.name("stream", names*))
  private val ownsStream = shared.isEmpty

  private val limit = if (runsApart) 1 else Task.Most

  // The changes that wake the task for the instance `id`, and add `entries` to its stream unless it is a shared one. If
  // a turn is running, it sees the new entries when it ends.
  def delivery(id: String, entries: Vector[String], wake: Wake = Wake.Start): Map[Key, Change] =
    Map(Key(name, id) -> Change(wake = Some(wake))) ++ Option.when(ownsStream)(Key(streams, id) -> Change(append = entries))

  def run(store: Store, claim: Claim, background: Background): Unit = turn(store, claim, background).foreach(body)

  def turn(store: Store, claim: Claim, background: Background): Option[Task.Turn] = {
    val progress = claim.value.text.fold(Progress(0L))(Records.progress.decode)
    // Reads one more, to know whether there are others.
    val entries  = store.read(Key(streams, claim.key.id), progress.position, limit + 1)
    // The store may have swallowed the interruption of `close`.
    background.proceed()
    // If only later entries are left, another runtime has completed and removed the next one, so it has the task now.
    Option.when(entries.headOption.forall(_.position == progress.position + 1))(new Task.Turn(this, store, claim, background, progress, entries))
  }
}

private[runtime] object Task {
  // How many entries a view or the deadlines process at once, within the time of a lease.
  val Most = 100

  // Conflicts once the turn has ended, since every write that ends a turn changes the version of the key.
  def renewal(claim: Claim, lease: FiniteDuration): Map[Key, Change] =
    Map(claim.key -> Change(expect = Some(claim.value.version), wake = Some(Wake.Set(Some(lease)))))

  // Limited to what a FiniteDuration can hold, about 292 years. A task that wakes too soon waits again.
  def delay(millis: Long): FiniteDuration = millis.max(0L).min(Long.MaxValue.nanos.toMillis).millis

  // The work that a task does for one claim, on the first entries that it hasn't completed. Each of its writes
  // conflicts once another runtime has taken the task. `next` has one entry more than `entries` if there are others.
  final class Turn(task: Task, store: Store, val claim: Claim, background: Background, val progress: Progress, next: Vector[Entry]) {
    val entries: Vector[Entry] = next.take(task.limit)
    val isLast: Boolean        = next.size <= task.limit
    def id: String             = claim.key.id

    // Completes `entries`, then continues after `delay` if there is one, or at once if there are other entries. It
    // conflicts if entries were added after the last ones.
    def completion(deadlines: Vector[Deadline], delay: Option[FiniteDuration], isLast: Boolean = this.isLast): Map[Key, Change] = {
      val position = entries.lastOption.fold(progress.position)(_.position)
      val end      = Change(expect = Option.when(isLast)(position), trim = Option.when(task.ownsStream && entries.nonEmpty)(position))
      // An empty change would still lock the stream in some stores.
      Option.when(end != Change())(Key(task.streams, id) -> end).toMap + save(
        Progress(position, deadlines = deadlines),
        if (isLast) delay else Some(Duration.Zero)
      )
    }

    // If entries were added meanwhile, it continues at once with them. Returns false if another runtime has taken the
    // task, or if a key of `others` doesn't have the expected version.
    def finish(deadlines: Vector[Deadline] = Vector.empty, delay: Option[FiniteDuration] = None, others: Map[Key, Change] = Map.empty): Boolean =
      store.write(others ++ completion(deadlines, delay)) || {
        // The store may have swallowed the interruption of `close`.
        background.proceed()
        store.write(others ++ completion(deadlines, delay, isLast = false))
      }

    // Starts a new lease, since a renewal of the current one can conflict with this write.
    def giveUp(attempts: Int, error: String, lease: FiniteDuration): Option[Turn] = {
      val nextProgress  = progress.copy(failures = 0, giveUp = Some(GiveUp(attempts, error)))
      val (key, change) = save(nextProgress, Some(lease))
      Option.when(store.write(Map(key -> change))) {
        val current = Claim(key, Value(claim.value.version + 1, change.put))
        background.renewInstead(current)
        new Turn(task, store, current, background, nextProgress, next)
      }
    }

    def retry(delay: FiniteDuration): Unit =
      store.write(Map(save(progress.copy(failures = progress.failures + 1), Some(delay)))): Unit

    // Completes nothing, so that the task can be taken again at once.
    def release(): Boolean = store.write(Map(save(progress, Some(Duration.Zero))))

    private def save(progress: Progress, delay: Option[FiniteDuration]): (Key, Change) =
      claim.key -> Change(expect = Some(claim.value.version), put = Some(Records.progress.encode(progress)), wake = Some(Wake.Set(delay)))
  }
}
