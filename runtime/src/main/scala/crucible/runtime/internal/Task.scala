package crucible.runtime.internal

import scala.concurrent.duration.*

import crucible.runtime.Store
import crucible.runtime.Store.*
import crucible.runtime.internal.Records.{Deadline, Progress}

/**
  * The background work of one view, of one policy or of the deadlines, for the instances of an aggregate. Each instance has a stream of
  * what there is to do, and a key with the progress in it, whose wake time is when to go on.
  * `describe` says what it does for an id. `runsApart` is true for a task that can take long, such as one that calls what the application
  * gives, which mustn't hold back the background's steps. It does one entry at once. A task can read the streams `shared` instead of its
  * own, such as the histories of the instances.
  */
final private[runtime] class Task(names: List[String], val runsApart: Boolean, shared: Option[String] = None)(val describe: String -> String)(
  body: Task.Turn -> Unit
) {
  val name: String       = Records.name("task", names*)
  // It comes after the state or the history of the instance in the order of the keys, so that a store that writes them in this order
  // finds first that the instance has changed.
  private val streams    = shared.getOrElse(Records.name("stream", names*))
  private val ownsStream = shared.isEmpty

  private val limit = if (runsApart) 1 else Task.Most

  /**
    * The changes that give `entries` of the instance `id` to this task, unless they are in the stream that it shares, and that make it
    * go on at once unless it waits or runs already. A turn that runs sees them when it ends.
    */
  def delivery(id: String, entries: Vector[String], wake: Wake = Wake.Start): Map[Key, Change] =
    Map(Key(name, id) -> Change(wake = Some(wake))) ++ Option.when(ownsStream)(Key(streams, id) -> Change(append = entries))

  /**
    * Does what there is to do for `claim`, which took this task for one instance.
    */
  def run(store: Store, claim: Claim, background: Background): Unit = turn(store, claim, background).foreach(body)

  /**
    * What there is to do for `claim`, or `None` if another runtime has done it since.
    */
  def turn(store: Store, claim: Claim, background: Background): Option[Task.Turn] = {
    val progress = Task.progressIn(claim.value)
    // One more, to know whether these are the last ones.
    val entries  = store.read(Key(streams, claim.key.id), progress.position, limit + 1)
    // The store may have swallowed the interruption of `close`.
    background.proceed()
    // Without the next entry, another runtime has completed it since, so it has the task.
    Option.when(entries.headOption.forall(_.position == progress.position + 1))(new Task.Turn(this, store, claim, background, progress, entries))
  }
}

private[runtime] object Task {
  // How many entries a view or the deadlines do at once, within the time of a lease.
  val Most = 100

  def progressIn(value: Value): Progress = value.text.fold(Progress(0L, 0, Vector.empty))(Records.progress.decode)

  /**
    * The change that moves the end of the lease of `claim` to `lease` from now. Every write that ends a turn changes the version of its
    * key, so this one conflicts after it.
    */
  def renewal(claim: Claim, lease: FiniteDuration): Map[Key, Change] =
    Map(claim.key -> Change(expect = Some(claim.value.version), wake = Some(Wake.Set(Some(lease)))))

  /**
    * A delay of `millis`, or the longest one that a `FiniteDuration` can hold, about 292 years. A task that is taken too soon waits
    * again.
    */
  def delay(millis: Long): FiniteDuration = millis.max(0L).min(Long.MaxValue.nanos.toMillis).millis

  /**
    * What `task` does after `claim`, with the first `entries` that it hasn't completed, which are all of them if `isLast`. Each write
    * conflicts once another runtime has taken the task, after the end of the lease. `next` has one entry more than it does at once,
    * if there is one.
    */
  final class Turn(task: Task, store: Store, val claim: Claim, background: Background, val progress: Progress, next: Vector[Entry]) {
    val entries: Vector[Entry] = next.take(task.limit)
    val isLast: Boolean        = next.size <= task.limit
    // That of the instance.
    def id: String             = claim.key.id

    /**
      * The changes that complete `entries`, and go on after `delay` if there is one, or at once if there are more entries. They
      * conflict if entries were added to the last ones meanwhile.
      */
    def completion(deadlines: Vector[Deadline], delay: Option[FiniteDuration], isLast: Boolean = this.isLast): Map[Key, Change] = {
      val position = entries.lastOption.fold(progress.position)(_.position)
      val end      = Change(expect = Option.when(isLast)(position), trim = Option.when(task.ownsStream && entries.nonEmpty)(position))
      // A change of nothing would still lock the stream in some stores.
      Option.when(end != Change())(Key(task.streams, id) -> end).toMap + save(
        Progress(position, 0, deadlines),
        if (isLast) delay else Some(Duration.Zero)
      )
    }

    /**
      * Writes the `completion` with `others`. If entries were added meanwhile, it goes on at once with them. It returns `false` once
      * another runtime has taken the task, or if a key of `others` doesn't have the version that it expects.
      */
    def finish(deadlines: Vector[Deadline] = Vector.empty, delay: Option[FiniteDuration] = None, others: Map[Key, Change] = Map.empty): Boolean =
      store.write(others ++ completion(deadlines, delay)) || {
        // The store may have swallowed the interruption of `close`.
        background.proceed()
        store.write(others ++ completion(deadlines, delay, isLast = false))
      }

    /**
      * Tries the first entry again after `delay`, before the others.
      */
    def retry(delay: FiniteDuration): Unit =
      store.write(Map(save(progress.copy(failures = progress.failures + 1), Some(delay)))): Unit

    /**
      * Completes nothing, so that the task can be taken again at once. It returns `false` if this runtime doesn't have the task any more.
      */
    def release(): Boolean = store.write(Map(save(progress, Some(Duration.Zero))))

    private def save(progress: Progress, delay: Option[FiniteDuration]): (Key, Change) =
      claim.key -> Change(expect = Some(claim.value.version), put = Some(Records.progress.encode(progress)), wake = Some(Wake.Set(delay)))
  }
}
