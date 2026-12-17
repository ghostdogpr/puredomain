package fixtures

import crucible.*

trait Later {
  def keep(send: () => Unit)(using CallContext): Unit
}

object Later extends Capability[Later]

/**
  * A task that counts what is added to it, and runs a function that its command holds.
  */
object Task extends Aggregate[String, Unit] {
  type State = Int

  enum Event {
    case Added
    case Ran
  }

  enum Command[+E, +A] {
    case Add                extends Command[Nothing, Unit]
    case Run(f: () => Unit) extends Command[Nothing, Unit]
  }

  def initial: State = 0

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Add    =>
      update(_ + 1)
      emit(Event.Added)
    case Command.Run(f) =>
      f()
      emit(Event.Ran)
  }
}

/**
  * Deliberately keeps its `send` for later, in a capability and in a command.
  */
object Keeper extends Policy[Later] {
  val on = from(Task) {
    case (task, Task.Event.Added) => Later.keep(() => send(Task(task, Task.Command.Add)): Unit)
    case (task, Task.Event.Ran)   => send(Task(task, Task.Command.Run(() => send(Task(task, Task.Command.Add)): Unit)))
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
