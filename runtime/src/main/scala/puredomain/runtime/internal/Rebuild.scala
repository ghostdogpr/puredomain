package puredomain.runtime.internal

import scala.concurrent.duration.*

import puredomain.Decider
import puredomain.runtime.Store
import puredomain.runtime.Store.*

// Fills one version of a view from the histories of one aggregate. Creating it starts it, unless a runtime has already
// done so.
final private[runtime] class Rebuild(store: Store, aggregate: String, view: String)(fold: (id: String) -> Unit) {
  private val directory        = Records.directory(aggregate)
  // How many instances were listed when the rebuild started. The view can be read once the first pass has folded these,
  // so new instances don't delay it.
  private val target: Key      = Key(Records.name("rebuild", view), directory.id)
  private val first: Task      = pass("first")
  // Runs an hour later. The events that older nodes save during a deploy don't wake the task of this version of the
  // view, so this pass finds them.
  private val second: Task     = pass("second")
  @volatile private var isDone = start()

  val passes: List[Task] = List(first, second)

  private def progress: Key = Key(first.name, directory.id)

  def isOver: Boolean = {
    if (!isDone) isDone = isReached(store.get(Set(target, progress)))
    isDone
  }

  private def start(): Boolean = {
    val current = store.get(Set(target, progress, directory))
    if (current.contains(target)) isReached(current)
    else {
      val count = current.get(directory).fold(0L)(_.version)
      val later = second.delivery(directory.id, Vector.empty, Wake.Set(Some(1.hour)))
      // With nothing to fill, the task of the view folds the first events. A test then sees its failures.
      val wakes = if (count == 0L) later else first.delivery(directory.id, Vector.empty) ++ later
      // Conflicts if another runtime has just started the rebuild.
      store.write(wakes + (target -> Change(expect = Some(0L), put = Some(Records.position.encode(count))))) && count == 0L
    }
  }

  private def isReached(current: Map[Key, Value]): Boolean = {
    val position = current.get(progress).fold(0L)(Task.progressIn(_).position)
    current.get(target).flatMap(_.text).exists(count => Records.position.decode(count) <= position)
  }

  private def pass(name: String): Task =
    new Task(List("rebuild", view, aggregate, name), runsApart = true, Some(Records.Instances))(_ =>
      s"Rebuilding $view from the history of $aggregate"
    )(
      visit
    )

  private def visit(turn: Task.Turn): Unit = {
    turn.entries.foreach { entry =>
      Decider
        .attempt(fold(entry.text))
        .fold(error => throw new IllegalStateException(s"Folding the history of $aggregate ${entry.text} failed.", error), identity)
    }
    turn.finish(): Unit
  }
}
