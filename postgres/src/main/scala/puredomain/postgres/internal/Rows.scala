package puredomain.postgres.internal

import com.augustnagro.magnum.{DbCon, DbTx}

import puredomain.{StateKeeper, View}
import puredomain.postgres.Table
import puredomain.runtime.{Formats, Json}

// The rows of a table of the application, as the JSON texts of a runtime.
final private[postgres] class Rows[P <: StateKeeper | View[?, ?]](table: Table[P], id: Json[Table.Id[P]], value: Json[Table.Value[P]]) {
  def read(at: String)(using DbCon): String =
    find(at).getOrElse(throw new IllegalStateException(s"${table.getClass.getName} has nothing for $at, which was saved there."))

  // The state in a row that the store never wrote. A view has none, since its values must come from events.
  def readExisting(at: String)(using DbCon): Option[String] = table.part match {
    case _: StateKeeper => find(at)
    case _: View[?, ?]  => None
  }

  private def find(at: String)(using DbCon): Option[String] = table.read(id.decode(at)).map(value.encode)

  def write(at: String, text: String)(using DbTx): Unit = table.write(id.decode(at), value.decode(text))
}

private[postgres] object Rows {
  def find[P <: StateKeeper | View[?, ?]](table: Table[P], formats: Formats[?, ?]): Option[(String, Rows[P])] =
    formats.recordsOf(table.part).map { records =>
      // These are the formats of the aggregate or the view of `table`, but the compiler can't tell.
      records.name -> new Rows(table, records.id.asInstanceOf[Json[Table.Id[P]]], records.value.asInstanceOf[Json[Table.Value[P]]])
    }
}
