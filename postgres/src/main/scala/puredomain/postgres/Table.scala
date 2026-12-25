package puredomain.postgres

import com.augustnagro.magnum.{DbCon, DbTx}

import puredomain.{StateKeeper, View}

/**
  * A table of the application that keeps the states of an aggregate or the values of a view, so that SQL queries can
  * join them with other tables. The application creates it, and only the store should write to it. An aggregate starts
  * from the rows that are already there. A view needs an empty table, and another one when its version is raised.
  */
abstract class Table[P <: StateKeeper | View[?, ?]](private[postgres] val part: P) {

  /**
    * Returns exactly the state or the value that `write` was last given for `id`.
    */
  def read(id: Table.Id[P])(using DbCon): Option[Table.Value[P]]

  /**
    * Replaces the state or the value of `id`. It runs in the transaction that saves the command or the view.
    */
  def write(id: Table.Id[P], value: Table.Value[P])(using DbTx): Unit
}

object Table {

  /**
    * The ids of an aggregate, or the keys of a view.
    */
  type Id[P] = P match {
    case View[k, ?] => k
    case WithId[i]  => i
  }

  /**
    * The states of an aggregate, or the values of a view.
    */
  type Value[P] = P match {
    case View[?, v]   => v
    case WithState[s] => s
  }

  private type WithId[I]    = StateKeeper { type Id = I }
  private type WithState[S] = StateKeeper { type State = S }
}
