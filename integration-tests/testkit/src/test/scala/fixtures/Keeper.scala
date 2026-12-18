package fixtures

import crucible.*

trait Later {
  def keep(send: () => Unit)(using CallKey): Unit
}

object Later extends Capability[Later]

/**
  * A task that counts what is added to it. It deliberately accepts to remove more than that, so that its rule breaks.
  */
object Task extends Aggregate[String, Unit] {
  type State = Int

  enum Event {
    case Added
  }

  enum Command[+E, +A] {
    case Add                     extends Command[Nothing, Unit]
    case Remove(count: Int)      extends Command[Nothing, Unit]
    case RemoveLater(count: Int) extends Command[Nothing, Unit]
  }

  def initial: State = 0

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Add                =>
      update(_ + 1)
      emit(Event.Added)
    case Command.Remove(count)      => update(_ - count)
    case Command.RemoveLater(count) => schedule(1.hour)(Command.Remove(count))
  }

  override val invariants = List(
    invariant("a task never counts less than nothing")(_ >= 0)
  )
}

/**
  * Deliberately gives its `send` to a capability, with a command that removes too much.
  */
object Keeper extends Policy[Later] {
  val on = from(Task) {
    case (task, Task.Event.Added) => Later.keep(() => send(Task(task, Task.Command.Remove(3))): Unit)
  }
}

/**
  * Writes what is added to each task.
  */
object Journal extends Policy[Mail] {
  val on = from(Task) {
    case (task, Task.Event.Added) => Mail.write(task, "added")
  }
}

/**
  * A view that always fails.
  */
object Tally extends View[String, Int] {
  def initial = 0

  val on = from(Task) { case (_, Task.Event.Added) => throw new IllegalStateException("a broken tally") }
}
