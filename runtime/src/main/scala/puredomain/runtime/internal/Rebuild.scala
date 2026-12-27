package puredomain.runtime.internal

import scala.concurrent.duration.*

import puredomain.Decider
import puredomain.runtime.Store
import puredomain.runtime.Store.*
import puredomain.runtime.internal.Records.PassProgress

// Fills one version of a view from the histories of one aggregate. Creating it starts it, unless a runtime has already
// done so.
final private[runtime] class Rebuild(store: Store, aggregate: String, view: String)(fold: (id: String, lease: Leases#Lease) -> Unit) extends Work {
  private val history          = Records.history(aggregate)
  private val first            = keyOf("first")
  // Runs an hour later. The events that older nodes save during a deploy don't wake the task of this version of the
  // view, so this pass finds them.
  private val second           = keyOf("second")
  @volatile private var isDone = start()

  val passes: List[(String, Work)] = List(first.name -> this, second.name -> this)

  def describe: String -> String = _ => s"Rebuilding $view from the history of $aggregate"

  // The view can be read once the first pass is over.
  def isOver: Boolean = {
    if (!isDone) isDone = firstProgress.exists(_.isOver)
    isDone
  }

  def run(store: Store, lease: Leases#Lease): Unit = {
    val claim = lease.accept()
    val lines = store.list(history, None, isReversed = false, progressIn(claim.value).last, Task.Most)
    lease.proceed()
    lines.foreach { line =>
      Decider
        .attempt(fold(line.id, lease))
        .fold(error => throw new IllegalStateException(s"Folding the history of $aggregate ${line.id} failed.", error), identity)
    }
    store.write(Map(save(claim.key, claim.value.version, PassProgress(lines.lastOption.map(_.rank), isOver = lines.size < Task.Most)))): Unit
  }

  private def start(): Boolean =
    firstProgress.fold {
      // With nothing to fill, the task of the view folds the first events. A test then sees its failures.
      val isEmpty = store.list(history, None, isReversed = false, None, 1).isEmpty
      store.write(
        Map(save(first, 0L, PassProgress(None, isOver = isEmpty)), second -> Change(wake = Some(Wake.Set(Some(1.hour)))))
      ) && isEmpty
    }(_.isOver)

  private def keyOf(pass: String): Key = Key(Records.name("task", "rebuild", view, aggregate, pass), Records.name(aggregate))

  private def firstProgress: Option[PassProgress] = store.get(Set(first)).get(first).map(progressIn)

  private def progressIn(value: Value): PassProgress = value.text.fold(PassProgress(None, isOver = false))(Records.pass.decode)

  // Conflicts if another runtime has just started the rebuild or taken the pass.
  private def save(pass: Key, version: Long, progress: PassProgress): (Key, Change) = {
    val wake = Wake.Set(Option.when(!progress.isOver)(Duration.Zero))
    pass -> Change(expect = Some(version), put = Some(Records.pass.encode(progress)), wake = Some(wake))
  }
}
