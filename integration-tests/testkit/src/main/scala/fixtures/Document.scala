package fixtures

import purelogic.*

import crucible.{Aggregate, Model, Queries}

final case class Editor(name: String, admin: Boolean)

/**
  * A document that records who edits it, and that only an admin can lock, read from the context of each command.
  */
object Document extends Aggregate with Queries {
  type Id      = String
  type Context = Editor

  case class State(editors: List[String], locked: Boolean)

  case object Locked
  case class NotAdmin(name: String)

  enum Command[+E, +A] extends crucible.Command[E, A] {
    case Edit extends Command[Locked.type, List[String]]
    case Lock extends Command[NotAdmin, Unit]
  }

  enum Query[+E, +A] extends crucible.Query[E, A] {
    case HasEdited extends Query[Nothing, Boolean]
  }

  def initial: State = State(Nil, locked = false)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Edit =>
      ensureNot(get.locked, Locked)
      updateAndGet(s => s.copy(editors = s.editors :+ context.name)).editors
    case Command.Lock =>
      ensure(context.admin, NotAdmin(context.name))
      update(_.copy(locked = true))
  }

  def read[E, A](query: Query[E, A]): Read[E, A] = query match {
    case Query.HasEdited => get.editors.contains(context.name)
  }
}

/**
  * A model whose context is the editor who sends each command and query. It also lists Account, which doesn't read the
  * context.
  */
object Wiki extends Model {
  type Context = Editor
  def aggregates = List(Document, Account)
}
