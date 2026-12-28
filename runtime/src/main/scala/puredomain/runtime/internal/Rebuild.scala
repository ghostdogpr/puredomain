package puredomain.runtime.internal

import scala.annotation.tailrec
import scala.collection.immutable.SeqMap
import scala.concurrent.duration.*

import puredomain.Decider
import puredomain.runtime.{Formats, Store}
import puredomain.runtime.Store.{Key, Row, Schedule}
import puredomain.runtime.internal.Records.{Addition, PassProgress}

// Fills one version of a view from the histories of one aggregate, or from its states if it keeps no history.
final private[runtime] class Rebuild(store: Store, view: Formats.View[?, ?], source: Formats.Aggregate[?, ?, ?, ?, ?], task: Task, hasFill: Boolean)(
  fold: (id: String, rank: String, lease: Leases#Lease) -> Unit
) extends Work {
  private val aggregate        = source.name
  private val hasStates        = source.evolution.isEmpty
  private val instances        = if (hasStates) Keys.instances(aggregate) else Keys.contents(aggregate)
  private val additions        = Keys.additions(aggregate)
  private val first            = keyOf("first")
  // Runs an hour later. The events that older nodes save during a deploy don't wake the task of this version of the
  // view, so this pass finds them.
  private val second           = keyOf("second")
  @volatile private var isDone = false

  val passes: List[(String, Work)] = List(first.group -> this, second.group -> this)

  def describe: String -> String = _ => s"Filling ${view.versionName} from $aggregate"

  // The view can be read once the first pass is over.
  def isOver: Boolean = {
    if (!isDone) isDone = firstProgress.exists(_.isOver)
    isDone
  }

  // Why the view can't be added. The instances can come from a runtime that has just started it.
  def refusal: Option[String] =
    Option.when(hasStates && !hasFill && firstProgress.isEmpty && hasInstances && firstProgress.isEmpty) {
      s"${view.name} is new and reads $aggregate, which already has instances but keeps no history.\n" +
        s"Add a fill to ${view.name} that says what they give."
    }

  private def hasInstances: Boolean = store.list(instances, None, isReversed = false, limit = 1).nonEmpty

  @tailrec def start(time: Long): Unit = {
    val saved = store.get(Set(first, additions))
    if (!saved.contains(first)) {
      // With nothing to fill, the task of the view folds the first events. A test then sees its failures.
      val isEmpty  = !hasInstances
      val passes   = Write(schedule = SeqMap(second -> Schedule.Set(Some(1.hour))) ++ Option.when(!isEmpty)(first -> Schedule.Set(Some(Duration.Zero))))
      val texts    = put(first, 0L, PassProgress(None, isOver = isEmpty)) ++ put(second, 0L, PassProgress(None, isOver = false))
      val addition = if (hasStates) changeAdditions(saved)(_ :+ Addition(task.names, time)) else Write.Nothing
      if (!(texts ++ passes ++ addition).saveTo(store)) start(time)
    }
  }

  def run(store: Store, lease: Leases#Lease): Unit = {
    val claim   = lease.claim
    // Starts from the newest one, or it could follow the new instances forever. The first page also has all the states that
    // are only in a table of the application, whose version is 0.
    val lines   = store.list(instances, Records.pass.decode(claim.text).last, isReversed = true, Task.Most)
    val done    = lines.map(_._2.text).grouped(Task.Most).flatMap(task.withoutEntries(store, _)).toSet
    lease.proceed()
    lines.foreach((rank, row) => if (!done(row.text)) foldOne(row.text, rank, lease))
    val isOver  = lines.count(_._2.version > 0) < Task.Most
    val removal =
      if (isOver && hasStates && claim.key == second) changeAdditions(store.get(Set(additions)))(_.filterNot(_.task == task.names))
      else Write.Nothing
    // Conflicts if another runtime has taken the pass.
    val end     = put(claim.key, claim.version, PassProgress(lines.lastOption.map(_._1), isOver)) ++
      Write(schedule = SeqMap(claim.key -> Schedule.Set(Option.when(!isOver)(Duration.Zero))))
    (end ++ removal).saveTo(store): Unit
  }

  private def foldOne(id: String, rank: String, lease: Leases#Lease): Unit =
    Decider.attempt(fold(id, rank, lease)).fold(error => throw new IllegalStateException(s"${describe(id)} $id failed.", error), identity)

  private def changeAdditions(saved: Map[Key, Row])(change: List[Addition] => List[Addition]): Write = {
    val last = saved.get(additions)
    Write.change(
      additions,
      last.fold(0L)(_.version),
      Records.additions.encode(change(last.fold(Nil)(row => Records.additions.decode(row.text))))
    )
  }

  private def keyOf(pass: String): Key = Key(Keys.tasks(List("rebuild", view.versionName, aggregate, pass)), Keys.join(aggregate))

  private def firstProgress: Option[PassProgress] = store.get(Set(first)).get(first).map(row => Records.pass.decode(row.text))

  private def put(pass: Key, version: Long, progress: PassProgress): Write = Write.change(pass, version, Records.pass.encode(progress))
}
