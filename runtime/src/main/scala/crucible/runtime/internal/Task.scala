package crucible.runtime.internal

import scala.concurrent.duration.*

import crucible.runtime.Store
import crucible.runtime.Store.*
import crucible.runtime.internal.Records.{Deadline, Progress}

/**
  * The background work of one view, of one policy or of the deadlines, for the instances of an aggregate. Each instance keeps it in
  * its partition: a stream of what there is to do, and, under `key`, the progress in it, whose wake time is when to go on.
  * `describe` says what it does for an id. `runsApart` is true for a task that calls what the application gives, such as a policy's
  * capabilities, which mustn't hold back the background's steps. It does one entry at once.
  */
final private[runtime] class Task(name: List[String], val runsApart: Boolean)(val describe: String -> String)(body: Task.Turn -> Unit) {
  val key: Key            = Records.key("task", name*)
  // It comes after the state or the history of the instance in the order of the keys, so that a store that writes them in this order
  // finds first that the instance has changed.
  private val stream: Key = Records.key("stream", name*)

  private val limit = if (runsApart) 1 else Task.Most

  /**
    * The changes that give `entries` to this task, which goes on at once unless it waits or runs already. A turn that runs sees them when
    * it ends.
    */
  def delivery(entries: Vector[String], wake: Wake = Wake.Start): Map[Key, Change] =
    Map(stream -> Change(append = entries), key -> Change(wake = Some(wake)))

  /**
    * Does what there is to do for `claim`, which took this task in one partition.
    */
  def run(store: Store, claim: Claim, background: Background): Unit = {
    val progress = claim.value.fold(Progress(0L, 0, Vector.empty))(Records.progress.decode)
    // One more, to know whether these are the last ones.
    val entries  = store.read(claim.partition, stream, progress.position, limit + 1)
    // The store may have swallowed the interruption of `close`.
    background.proceed()
    // Without the next entry, another runtime has completed it since, so it has the task.
    if (entries.headOption.forall(_.position == progress.position + 1))
      body(new Task.Turn(this, store, claim, background, progress, entries))
  }
}

private[runtime] object Task {
  // How many entries a view or the deadlines do at once, within the time of a lease.
  private val Most = 100

  /**
    * The change that moves the end of the lease of `claim` to `lease` from now. Every write that ends a turn changes the version of its
    * key, so this one conflicts after it.
    */
  def renewal(claim: Claim, lease: FiniteDuration): Map[Key, Change] =
    Map(claim.key -> Change(expect = Some(claim.version), wake = Some(Wake.Set(Some(lease)))))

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
    import task.stream
    val entries: Vector[Entry] = next.take(task.limit)
    val isLast: Boolean        = next.size <= task.limit
    def partition: Partition   = claim.partition

    /**
      * The changes that complete `entries`, and go on after `delay` if there is one, or at once if there are more entries. They
      * conflict if entries were added to the last ones meanwhile.
      */
    def completion(deadlines: Vector[Deadline], delay: Option[FiniteDuration], isLast: Boolean = this.isLast): Map[Key, Change] = {
      val position = entries.lastOption.fold(progress.position)(_.position)
      Map(
        stream -> Change(expect = Option.when(isLast)(position), trim = Option.when(entries.nonEmpty)(position)),
        save(Progress(position, 0, deadlines), if (isLast) delay else Some(Duration.Zero))
      )
    }

    /**
      * Writes the `completion` with `others`, which expect nothing. If entries were added meanwhile, it goes on at once with them.
      */
    def finish(deadlines: Vector[Deadline] = Vector.empty, delay: Option[FiniteDuration] = None, others: Map[Key, Change] = Map.empty): Unit =
      if (!store.write(partition, others ++ completion(deadlines, delay))) {
        // The store may have swallowed the interruption of `close`.
        background.proceed()
        // This one is only refused once another runtime has taken the task.
        store.write(partition, others ++ completion(deadlines, delay, isLast = false)): Unit
      }

    /**
      * Tries the first entry again after `delay`, before the others.
      */
    def retry(delay: FiniteDuration): Unit =
      store.write(partition, Map(save(progress.copy(failures = progress.failures + 1), Some(delay)))): Unit

    /**
      * Completes nothing, so that the task can be taken again at once.
      */
    def release(): Unit = store.write(partition, Map(save(progress, Some(Duration.Zero)))): Unit

    private def save(progress: Progress, delay: Option[FiniteDuration]): (Key, Change) =
      claim.key -> Change(expect = Some(claim.version), put = Some(Records.progress.encode(progress)), wake = Some(Wake.Set(delay)))
  }
}
