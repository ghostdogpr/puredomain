package fixtures

import puredomain.*

final case class Editor(name: String, admin: Boolean)

object Document extends Aggregate[String, Editor] {
  case class State(editors: List[String], locked: Boolean) {
    def edit(by: String): State = copy(editors = editors :+ by)
    def lock: State             = copy(locked = true)
  }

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
      update(_.edit(context.name))
      state.editors
    case Command.Lock =>
      mustBeAdmin
      update(_.lock)
  }

  def mustBeAdmin: Rule[NotAdmin] = ensure(context.admin, NotAdmin(context.name))

  def hasEdited(document: Id): Query[Nothing, Boolean] = query(document) {
    state.editors.contains(context.name)
  }

  val all = queryAll(state.editors)

  val editedBy = queryAllBy(state.editors)(state.editors)
}

val Wiki = Model(Document, Account)
