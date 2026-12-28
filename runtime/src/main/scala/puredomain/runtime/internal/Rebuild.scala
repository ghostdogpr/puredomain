package puredomain.runtime.internal

import scala.annotation.tailrec
import scala.concurrent.duration.*

import puredomain.Decider
import puredomain.runtime.{Formats, Store}
import puredomain.runtime.Store.*
import puredomain.runtime.internal.Records.{Addition, PassProgress}

// Fills one version of a view from the histories of one aggregate, or from its states if it keeps no history.
final private[runtime] class Rebuild(store: Store, view: Formats.View[?, ?], source: Formats.Aggregate[?, ?, ?, ?, ?], task: Task, hasFill: Boolean)(
  fold: (id: String, place: Option[Int], lease: Leases#Lease) -> Unit
) extends Work {
  private val aggregate        = source.name
  private val hasStates        = source.evolution.isEmpty
  private val instances        = source.content
  private val additions        = Records.additionsOf(aggregate)
  private val first            = keyOf("first")
  // Runs an hour later. The events that older nodes save during a deploy don't wake the task of this version of the
  // view, so this pass finds them.
  private val second           = keyOf("second")
  @volatile private var isDone = false

  val passes: List[(String, Work)] = List(first.name -> this, second.name -> this)

  def describe: String -> String = _ => s"Filling ${view.versionName} from $aggregate"

  // The view can be read once the first pass is over.
  def isOver: Boolean = {
    if (!isDone) isDone = firstProgress.exists(_.isOver)
    isDone
  }

  // Why the view can't be added. The instances can come from a runtime that has just started it.
  def refusal: Option[String] =
    Option.when(hasStates && !hasFill && firstProgress.isEmpty && hasInstances(None) && firstProgress.isEmpty) {
      s"${view.name} is new and reads $aggregate, which already has instances but keeps no history.\n" +
        s"Add a fill to ${view.name} that says what they give."
    }

  // A deleted instance has no value.
  @tailrec private def hasInstances(after: Option[String]): Boolean = {
    val lines = store.list(instances, None, isReversed = false, after, Task.Most)
    lines.exists(_.value.nonEmpty) ||
      (if (lines.size < Task.Most) rows(_.text.nonEmpty).exists(_.nonEmpty) else hasInstances(lines.lastOption.map(_.rank)))
  }

  // The rows of the application, page after page, with their places in its table.
  private def rows(isWanted: Value -> Boolean): Iterator[Seq[(String, Int)]] =
    store.ids(instances).iterator.zipWithIndex.grouped(Task.Most).map { page =>
      val values = store.get(page.map((id, _) => Key(instances, id)).toSet)
      page.filter((id, _) => values.get(Key(instances, id)).exists(isWanted))
    }

  @tailrec def start(time: Long): Unit = {
    val saved = store.get(Set(first, additions))
    if (!saved.contains(first)) {
      // With nothing to fill, the task of the view folds the first events. A test then sees its failures.
      val isEmpty  = store.list(instances, None, isReversed = false, None, 1).isEmpty && store.ids(instances).isEmpty
      val passes   = Map(save(first, 0L, PassProgress(None, isOver = isEmpty)), second -> Change(wake = Some(Wake.Set(Some(1.hour)))))
      val addition = Option.when(hasStates)(changeAdditions(saved)(_ :+ Addition(task.name, task.streams, time)))
      if (!store.write(passes ++ addition)) start(time)
    }
  }

  def run(store: Store, lease: Leases#Lease): Unit = {
    val claim   = lease.accept()
    val last    = progressIn(claim.value).last
    // Those that PureDomain never wrote. They come before the list, which then has the ones that another view fills meanwhile.
    if (last.isEmpty) rows(_.version == 0).foreach { page =>
      lease.proceed()
      page.foreach((id, place) => foldOne(id, Some(place), lease))
    }
    // Starts from the newest one, or it could follow the new instances forever.
    val lines   = store.list(instances, None, isReversed = true, last, Task.Most)
    lease.proceed()
    lines.foreach(line => foldOne(line.id, None, lease))
    val isOver  = lines.size < Task.Most
    val removal =
      Option.when(isOver && hasStates && claim.key == second)(changeAdditions(store.get(Set(additions)))(_.filterNot(_.task == task.name)))
    store.write(Map(save(claim.key, claim.value.version, PassProgress(lines.lastOption.map(_.rank), isOver))) ++ removal): Unit
  }

  private def foldOne(id: String, place: Option[Int], lease: Leases#Lease): Unit =
    Decider.attempt(fold(id, place, lease)).fold(error => throw new IllegalStateException(s"${describe(id)} $id failed.", error), identity)

  private def changeAdditions(saved: Map[Key, Value])(change: List[Addition] => List[Addition]): (Key, Change) = {
    val value = saved.getOrElse(additions, Value(0L, None))
    additions -> Change(expect = Some(value.version), put = Some(Records.additions.encode(change(value.text.fold(Nil)(Records.additions.decode)))))
  }

  private def keyOf(pass: String): Key = Key(Records.name("task", "rebuild", view.versionName, aggregate, pass), Records.name(aggregate))

  private def firstProgress: Option[PassProgress] = store.get(Set(first)).get(first).map(progressIn)

  private def progressIn(value: Value): PassProgress = value.text.fold(PassProgress(None, isOver = false))(Records.pass.decode)

  // Conflicts if another runtime has just started the rebuild or taken the pass.
  private def save(pass: Key, version: Long, progress: PassProgress): (Key, Change) = {
    val wake = Wake.Set(Option.when(!progress.isOver)(Duration.Zero))
    pass -> Change(expect = Some(version), put = Some(Records.pass.encode(progress)), wake = Some(wake))
  }
}
