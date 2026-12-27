package puredomain.postgres.internal

import com.augustnagro.magnum.{DbCon, DbTx}

import puredomain.postgres.Table
import puredomain.runtime.{Formats, Json}

// The rows of a table of the application, as the JSON texts of a runtime.
final private[postgres] class Rows[I, V](table: Table[I, V], id: Json[I], value: Json[V]) {
  def read(at: String)(using DbCon): String =
    find(at).getOrElse(throw new IllegalStateException(s"${table.getClass.getName} has nothing for $at, which was saved there."))

  // The state in a row that the store never wrote. A view has none, since its values must come from events.
  def readExisting(at: String)(using DbCon): Option[String] = table.part match {
    case Table.Part.OfAggregate(_) => find(at)
    case Table.Part.OfView(_)      => None
  }

  private def find(at: String)(using DbCon): Option[String] = table.read(id.decode(at)).map(value.encode)

  def write(at: String, text: String)(using DbTx): Unit = table.write(id.decode(at), value.decode(text))

  def delete(at: String)(using DbTx): Unit = table.delete(id.decode(at))
}

private[postgres] object Rows {
  def find[I, V](table: Table[I, V], formats: Formats[?, ?]): Option[(String, Rows[I, V])] = {
    val part = table.part match {
      case Table.Part.OfAggregate(aggregate) => aggregate
      case Table.Part.OfView(view)           => view
    }
    formats.recordsOf(part).map { records =>
      // These are the formats of the aggregate or the view of `table`, but the compiler can't tell.
      records.name -> new Rows(table, records.id.asInstanceOf[Json[I]], records.value.asInstanceOf[Json[V]])
    }
  }
}
