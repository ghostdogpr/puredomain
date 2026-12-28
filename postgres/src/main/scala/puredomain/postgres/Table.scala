package puredomain.postgres

import com.augustnagro.magnum.{DbCon, DbTx}

import puredomain.{StateKeeper, View}
import puredomain.runtime.Json
import puredomain.runtime.internal.Keys

/**
  * A table of the application that keeps the states of an aggregate or the values of a view, so that SQL queries can
  * join them with other tables. The application creates it, and only the store should write to it. An aggregate starts
  * from the rows that are already there. A view needs an empty table, and another one when its version is raised.
  *
  * The [[Json]] codecs of the ids and of the values must be the same here and where the runtime is created.
  */
abstract class Table[I, V] private (
  private[postgres] val part: Table.Part[I, V],
  private[postgres] val id: Json[I],
  private[postgres] val value: Json[V]
) {

  /**
    * A table for `aggregate`. `ids` reads the ids of all the rows, in the order in which the keys of a view should list
    * them. A view with a `fill` from this aggregate gets the rows that PureDomain never wrote this way.
    */
  def this(aggregate: StateKeeper { type Id = I; type State = V }, ids: DbCon ?-> Vector[I])(using id: Json[I], state: Json[V]) =
    this(Table.partOf[I, V](Keys.nameOf(aggregate), () => aggregate.initial, connection => ids(using connection)), id, state)

  /**
    * A table for `view`.
    */
  def this(view: View[I, V])(using key: Json[I], value: Json[V]) = this(Table.partOf(view), key, value)

  /**
    * Returns exactly the state or the value that `write` was last given for `id`.
    */
  def read(id: I)(using DbCon): Option[V]

  /**
    * Replaces the state or the value of `id`. It runs in the transaction that saves the command or the view.
    */
  def write(id: I, value: V)(using DbTx): Unit

  /**
    * Writes the `initial` state of the aggregate for an instance that is deleted, so its data is gone and its row stays.
    * Override it with a `DELETE` to remove the row.
    */
  def delete(id: I)(using DbTx): Unit = write(id, part.initial())
}

object Table {
  // What a table keeps: the group of the states or of the values, that of the instances of an aggregate, and how those of
  // the pages of a view start. All the ids of a view are in the store, so `ids` then has none.
  final private[postgres] class Part[I, V](
    val main: String,
    val instances: Option[String],
    val pages: Option[String],
    val initial: () -> V,
    val ids: DbCon -> Vector[I]
  )

  private def partOf[I, V](aggregate: String, initial: () -> V, ids: DbCon -> Vector[I]): Part[I, V] =
    new Part(Keys.contents(aggregate), Some(Keys.instances(aggregate)), None, initial, ids)

  private def partOf[I, V](view: View[I, V]): Part[I, V] = {
    val name = Keys.versionOf(view)
    new Part(Keys.values(name), None, Some(Keys.pages(name, None).init), () => view.initial, _ => Vector.empty)
  }
}
