package puredomain.jdbc.internal

import com.augustnagro.magnum.{DbCon, DbTx}

import puredomain.jdbc.Table
import puredomain.runtime.internal.Keys

final private[jdbc] class Rows[I, V](table: Table[I, V]) {

  export table.part.{instances, main}

  // Only the store inserts rows, so once all rows are saved this stays true.
  @volatile var isSaved = false

  def read(ids: Vector[String])(using DbCon): Map[String, String] = {
    val keys  = ids.map(id => id -> table.id.decode(id))
    val found = if (keys.isEmpty) Map.empty[I, V] else table.readAll(keys.map(_._2))
    keys.flatMap((id, key) => found.get(key).map(value => id -> table.value.encode(value))).toMap
  }

  def missing(id: String): Nothing = throw new IllegalStateException(s"${table.getClass.getName} has nothing for $id, which was saved there.")

  def ids(using DbCon): Vector[String] = table.part.ids(summon[DbCon]).map(id => Keys.ascii(table.id.encode(id))).distinct

  def write(id: String, json: String)(using DbTx): Unit = table.write(table.id.decode(id), table.value.decode(json))

  def delete(id: String)(using DbTx): Unit = if (read(Vector(id)).nonEmpty) table.delete(table.id.decode(id))
}
