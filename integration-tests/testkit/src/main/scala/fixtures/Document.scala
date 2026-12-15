package fixtures

import crucible.*

final case class Editor(name: String, admin: Boolean)

/**
  * A document that records who edits it, and that only an admin can lock.
  */
object Document extends Aggregate[String, Editor] {
  case class State(editors: List[String], locked: Boolean)

  case object Locked
  case class NotAdmin(name: String)

  enum Command[+E, +A] {
    case Edit extends Command[Locked.type, List[String]]
    case Lock extends Command[NotAdmin, Unit]
  }

  def initial: State = State(Nil, locked = false)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Edit =>
      ensureNot(state.locked, Locked)
      update(s => s.copy(editors = s.editors :+ context.name))
      state.editors
    case Command.Lock =>
      ensure(context.admin, NotAdmin(context.name))
      update(_.copy(locked = true))
  }

  def hasEdited(document: Id): Query[Nothing, Boolean] = query(document) {
    state.editors.contains(context.name)
  }
}

/**
  * The wiki also lists Account, which reads no context.
  */
val Wiki = Model[Editor](Document, Account)
