package crucible.runtime.internal

import scala.concurrent.duration.*

import crucible.Decider
import crucible.runtime.Store
import crucible.runtime.Store.*

/**
  * Fills `view`, one version of a view, from the histories of `aggregate`, each with `fold`. Creating one starts it, unless a runtime
  * has started it before.
  */
final private[runtime] class Rebuild(store: Store, aggregate: String, view: String)(fold: (id: String) -> Unit) {
  private val directory        = Records.directory(aggregate)
  // How many instances were listed when the rebuild started. The view is ready once the first pass has done them, so that new ones can't
  // delay this.
  private val target: Key      = Key(Records.name("rebuild", view), directory.id)
  private val first: Task      = pass("first")
  // It finds the events of the servers that didn't know this version yet when the first one started, such as those that a deployment
  // replaces, since they don't wake the task of the view.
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
      // With nothing to fill, the first events are left to the task of the view, whose failures a test expects.
      val wakes = if (count == 0L) later else first.delivery(directory.id, Vector.empty) ++ later
      // It conflicts if another runtime has started the passes meanwhile.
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
