package puredomain.postgres.internal

import com.augustnagro.magnum.{DbCon, DbTx}

import puredomain.postgres.Table
import puredomain.runtime.internal.Keys

// The rows of a table of the application, as the JSON texts of a runtime.
final private[postgres] class Rows[I, V](table: Table[I, V]) {

  export table.part.{instances, main}

  def hasValues(group: String): Boolean = group == main || table.part.pages.exists(group.startsWith)

  def read(id: String)(using DbCon): String =
    find(id).getOrElse(throw new IllegalStateException(s"${table.getClass.getName} has nothing for $id, which was saved there."))

  def find(id: String)(using DbCon): Option[String] = table.read(table.id.decode(id)).map(table.value.encode)

  def ids(using DbCon): Vector[String] = table.part.ids(summon[DbCon]).map(id => Keys.ascii(table.id.encode(id))).distinct

  def write(id: String, json: String)(using DbTx): Unit = table.write(table.id.decode(id), table.value.decode(json))

  def delete(id: String)(using DbTx): Unit = if (find(id).nonEmpty) table.delete(table.id.decode(id))
}
