package crucible.runtime.internal

import scala.concurrent.duration.{Duration, FiniteDuration}

import crucible.runtime.Store
import crucible.runtime.Store.*
import crucible.runtime.internal.Records.{Deadline, Progress}

/**
  * The background work of one view, of one policy or of the deadlines, for the instances of an aggregate. Each instance keeps it in
  * its partition: a stream of what there is to do, and, under `key`, the progress in it, whose wake time is when to go on.
  * `describe` says what it does for an id. `runsApart` is true for a task that calls what the application gives, such as a policy's
  * capabilities, which mustn't hold back the background's steps. It does one entry at once.
  */
final private[runtime] class Task(val name: String, val runsApart: Boolean)(val describe: String => String)(body: Task.Turn => Unit) {
  val key: Key = Task.key(name)

  private val limit = if (runsApart) 1 else Task.Most

  /**
    * Does what there is to do for `claim`, which took this task in one partition.
    */
  def run(store: Store, claim: Claim): Unit = {
    val stream   = Task.stream(name)
    val progress = claim.value.fold(Progress(0L, 0, Vector.empty))(Records.progress.decode)
    // One more, to know whether these are the last ones.
    val entries  = store.read(claim.partition, stream, progress.position, limit + 1)
    body(new Task.Turn(store, claim, stream, progress, entries.take(limit), isLast = entries.size <= limit))
  }
}

private[runtime] object Task {
  // How many entries a view or the deadlines do at once, within the time of a lease.
  private val Most = 100

  private def key(name: String): Key    = Records.key("task", name)
  private def stream(name: String): Key = Records.key("entries", name)

  /**
    * A batch that gives `entries` to the task `name`, which goes on at once unless it waits or runs already. A turn that runs sees
    * them when it ends.
    */
  def delivery(name: String, entries: Vector[String], wake: Wake = Wake.Start): Batch =
    Batch(append = Map(stream(name) -> entries), wake = Map(key(name) -> wake))

  /**
    * A batch that moves the end of the lease of `claim` to `lease` from now. Every write that ends a turn changes the version of its
    * key, so this one conflicts after it.
    */
  def renewal(claim: Claim, lease: FiniteDuration): Batch =
    Batch(expect = Map(claim.key -> claim.version), wake = Map(claim.key -> Wake.Set(Some(lease))))

  /**
    * One batch for both, which have different keys.
    */
  def merge(a: Batch, b: Batch): Batch =
    Batch(a.expect ++ b.expect, a.put ++ b.put, a.append ++ b.append, a.trim ++ b.trim, a.wake ++ b.wake)

  /**
    * What a task does after `claim`, with the first `entries` that it hasn't completed, which are all of them if `isLast`. Each write
    * conflicts once another runtime has taken the task, after the end of the lease.
    */
  final class Turn(store: Store, claim: Claim, stream: Key, val progress: Progress, val entries: Vector[Entry], val isLast: Boolean) {
    def partition: Partition = claim.partition

    /**
      * A batch that completes `entries`, and goes on after `delay` if there is one, or at once if there are more entries. It
      * conflicts if entries were added to the last ones meanwhile.
      */
    def completion(deadlines: Vector[Deadline] = Vector.empty, delay: Option[FiniteDuration] = None): Batch = {
      val position = entries.lastOption.fold(progress.position)(_.position)
      val batch    = save(Progress(position, 0, deadlines), if (isLast) delay else Some(Duration.Zero))
      batch.copy(
        expect = if (isLast) batch.expect.updated(stream, position) else batch.expect,
        trim = if (entries.isEmpty) Map.empty else Map(stream -> position)
      )
    }

    /**
      * Writes `batch`, which has a `completion` and expects nothing else. If entries were added meanwhile, it goes on at once with
      * them.
      */
    def finish(batch: Batch = completion()): Unit =
      if (!store.write(partition, batch)) {
        val next = batch.copy(expect = batch.expect - stream, wake = batch.wake.updated(claim.key, Wake.Set(Some(Duration.Zero))))
        // This one is only refused once another runtime has taken the task.
        store.write(partition, next): Unit
      }

    /**
      * Tries the first entry again after `delay`, before the others.
      */
    def retry(delay: FiniteDuration): Unit =
      store.write(partition, save(progress.copy(failures = progress.failures + 1), Some(delay))): Unit

    /**
      * Completes nothing, so that the task can be taken again at once.
      */
    def release(): Unit = store.write(partition, save(progress, Some(Duration.Zero))): Unit

    private def save(progress: Progress, delay: Option[FiniteDuration]): Batch =
      Batch(
        expect = Map(claim.key -> claim.version),
        put = Map(claim.key -> Records.progress.encode(progress)),
        wake = Map(claim.key -> Wake.Set(delay))
      )
  }
}
