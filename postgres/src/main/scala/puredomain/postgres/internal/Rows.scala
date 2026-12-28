package puredomain.postgres.internal

import com.augustnagro.magnum.{DbCon, DbTx}

import puredomain.Model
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

  def ids(using DbCon): Vector[String] = table.ids.map(id.encode).distinct

  private def find(at: String)(using DbCon): Option[String] = table.read(id.decode(at)).map(value.encode)

  def write(at: String, text: String)(using DbTx): Unit = table.write(id.decode(at), value.decode(text))

  def delete(at: String)(using DbTx): Unit = table.delete(id.decode(at))
}

private[postgres] object Rows {
  // Whether the application overrides `ids`. Calling it would read the whole table each time that a runtime starts.
  private def hasIds(table: Table[?, ?]): Boolean =
    table.getClass.getMethod("ids", classOf[DbCon]).getDeclaringClass != classOf[Table[?, ?]]

  def find[I, V](table: Table[I, V], formats: Formats[?, ?]): Option[(String, Rows[I, V])] = {
    val part = table.part match {
      case Table.Part.OfAggregate(aggregate) =>
        formats.fillsFrom(aggregate).headOption.filter(_ => !hasIds(table)).foreach { view =>
          val name = Model.nameOf(table.getClass)
          throw new IllegalArgumentException(
            s"$view has a fill from ${Model.nameOf(aggregate.getClass)}, whose states are in $name. Override ids in $name, so that $view gets all its rows."
          )
        }
        aggregate
      case Table.Part.OfView(view)           => view
    }
    formats.recordsOf(part).map { records =>
      // These are the formats of the aggregate or the view of `table`, but the compiler can't tell.
      records.name -> new Rows(table, records.id.asInstanceOf[Json[I]], records.value.asInstanceOf[Json[V]])
    }
  }
}
