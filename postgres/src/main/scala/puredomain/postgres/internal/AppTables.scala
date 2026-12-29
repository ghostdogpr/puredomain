package puredomain.postgres.internal

import com.augustnagro.magnum.{DbCon, DbTx}

import puredomain.postgres.Table
import puredomain.runtime.Store.{Key, Row}
import puredomain.runtime.internal.{Keys, Ranks}
import puredomain.runtime.internal.Records.Content

// Application tables hold the actual values. Version 0 identifies rows the store has never saved.
final private[postgres] class AppTables(tables: List[Table[?, ?]])(select: DbCon ?-> Set[Key] -> Map[Key, Row]) {
  import AppTables.*

  private val all: List[Rows[?, ?]] = tables.map(new Rows(_))

  def isUsed(group: String): Boolean = all.exists(rows => rows.hasValues(group) || rows.instances.contains(group))

  def get(keys: Set[Key])(using DbCon): Map[Key, Row] = {
    val saved   = select(keys)
    val initial = for {
      key  <- keys -- saved.keySet
      // The values of a view must come from events.
      rows <- all.find(rows => rows.main == key.group && rows.instances.nonEmpty)
      id   <- idOf(key, None, rows)
      json <- rows.find(id)
    } yield key -> Row(0L, Content(None, id, json).text)
    saved.map((key, row) => key -> complete(key.group, row)) ++ initial
  }

  def list(group: String, isStart: Boolean)(page: Vector[(String, Row)])(using DbCon): Vector[(String, Row)] =
    all.filter(_ => isStart).find(_.instances.contains(group)).fold(Vector.empty)(listUnsaved) ++
      page.map((id, row) => (id, complete(group, row)))

  // Process rows in reverse so a partial rebuild preserves the positions of the remaining rows.
  private def listUnsaved(rows: Rows[?, ?])(using DbCon): Vector[(String, Row)] = {
    def keyOf(id: String) = Keys.of(rows.main, id)
    val ids               = rows.ids
    val saved             = ids.grouped(PageSize).flatMap(some => select(some.map(keyOf).toSet).keySet).toSet
    ids.filterNot(id => saved(keyOf(id))).zipWithIndex.map((id, place) => (Ranks.ofRow(place, id), Row(0L, id))).reverse
  }

  def refer(put: Map[Key, String]): Map[Key, String] = put.map { (key, text) =>
    key -> Some(text).filter(_ => all.exists(_.hasValues(key.group))).flatMap(Content.in).fold(text)(_.copy(json = InTable).text)
  }

  // Resolve ids before overwriting store rows because a row may contain the full id behind a hash.
  def changes(put: Map[Key, String])(using DbCon): List[DbTx ?=> Unit] =
    for {
      (key, text) <- put.toList
      rows        <- all.find(_.main == key.group)
      change      <- Content.in(text) match {
                       case Some(content) => Some((_: DbTx) ?=> rows.write(content.id, content.json))
                       case None          => idOf(key, select(Set(key)).get(key), rows).map(id => (_: DbTx) ?=> rows.delete(id))
                     }
    } yield change

  private def complete(group: String, row: Row)(using DbCon): Row = {
    val text = for {
      rows    <- all.find(_.hasValues(group))
      content <- Content.in(row.text) if content.json == InTable
    } yield content.copy(json = rows.read(content.id)).text
    text.fold(row)(text => row.copy(text = text))
  }

  // A key only has a hash of an id that is too long.
  private def idOf(key: Key, saved: Option[Row], rows: Rows[?, ?])(using DbCon): Option[String] =
    if (!Keys.isHash(key)) Some(key.id)
    else saved.flatMap(row => Content.in(row.text)).map(_.id).orElse(rows.ids.find(id => Keys.of(rows.main, id) == key))
}

private object AppTables {
  // An invalid JSON marker forces nodes without this table mapping to fail on read.
  private val InTable = "in a table of the application"

  private val PageSize = 100
}
