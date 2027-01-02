package puredomain.jdbc

import com.augustnagro.magnum.{DbCon, DbTx}

import puredomain.{StateKeeper, View}
import puredomain.runtime.Json
import puredomain.runtime.internal.Keys

/**
  * Maps aggregate states or view entries to an application table. The application creates the table and leaves writes
  * to the store. Use the same `Json` codecs here and in the runtime.
  *
  * Aggregates can start from existing rows. Each view version requires its own empty table.
  */
abstract class Table[I, V] private (
  private[jdbc] val part: Table.Part[I, V],
  private[jdbc] val id: Json[I],
  private[jdbc] val value: Json[V]
) {

  /**
    * `ids` lists all existing rows in an order that commands don't change. Lists and view fills use this order.
    */
  def this(aggregate: StateKeeper { type Id = I; type State = V }, ids: DbCon ?-> Vector[I])(using id: Json[I], state: Json[V]) =
    this(Table.partOf[I, V](Keys.nameOf(aggregate), () => aggregate.initial, connection => ids(using connection)), id, state)

  def this(view: View[I, V])(using key: Json[I], value: Json[V]) = this(Table.partOf(view), key, value)

  /**
    * Returns exactly the state or the value that `write` was last given for `id`.
    */
  def read(id: I)(using DbCon): Option[V]

  /**
    * Reads one or more rows, omitting missing ids. Override this method to read a page with one query.
    */
  def readAll(ids: Vector[I])(using DbCon): Map[I, V] = ids.flatMap(id => read(id).map(id -> _)).toMap

  /**
    * Replaces the state or the value of `id`. It runs in the transaction that saves the command or the view.
    */
  def write(id: I, value: V)(using DbTx): Unit

  /**
    * By default, deletion resets the row to the aggregate's `initial` state. Override this method to delete the row
    * instead.
    */
  def delete(id: I)(using DbTx): Unit = write(id, part.initial())
}

object Table {
  // View keys are already indexed by the store, so only aggregate tables supply ids.
  final private[jdbc] class Part[I, V](
    val main: String,
    val instances: Option[String],
    val initial: () -> V,
    val ids: DbCon -> Vector[I]
  )

  private def partOf[I, V](aggregate: String, initial: () -> V, ids: DbCon -> Vector[I]): Part[I, V] =
    new Part(Keys.contents(aggregate), Some(Keys.instances(aggregate)), initial, ids)

  private def partOf[I, V](view: View[I, V]): Part[I, V] =
    new Part(Keys.values(Keys.versionOf(view)), None, () => view.initial, _ => Vector.empty)
}
