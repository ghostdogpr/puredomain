package puredomain.postgres.internal

import com.augustnagro.magnum.{DbCon, DbTx}

import puredomain.postgres.Table
import puredomain.runtime.internal.Keys

// The rows of a table of the application, as the JSON texts of a runtime.
final private[postgres] class Rows[I, V](table: Table[I, V]) {

  // The group of the states or of the values, that of the instances of an aggregate, and how those of the pages of a view
  // start.
  val (main: String, instances: Option[String], pages: Option[String]) = table.part match {
    case Table.Part.OfAggregate(aggregate, _) =>
      val name = Keys.nameOf(aggregate)
      (Keys.contents(name), Some(Keys.instances(name)), None)
    case Table.Part.OfView(view)              =>
      val name = Keys.versionOf(Keys.nameOf(view), view)
      (Keys.values(name), None, Some(Keys.pages(name, None).init))
  }

  def hasValues(group: String): Boolean = group == main || pages.exists(group.startsWith)

  def read(id: String)(using DbCon): String =
    find(id).getOrElse(throw new IllegalStateException(s"${table.getClass.getName} has nothing for $id, which was saved there."))

  def find(id: String)(using DbCon): Option[String] = table.read(table.id.decode(id)).map(table.value.encode)

  // Those of a view are all in the store.
  def ids(using DbCon): Vector[String] = table.part match {
    case Table.Part.OfAggregate(_, ids) => ids(summon[DbCon]).map(id => Keys.ascii(table.id.encode(id))).distinct
    case Table.Part.OfView(_)           => Vector.empty
  }

  def write(id: String, json: String)(using DbTx): Unit = table.write(table.id.decode(id), table.value.decode(json))

  def delete(id: String)(using DbTx): Unit = if (find(id).nonEmpty) table.delete(table.id.decode(id))
}
