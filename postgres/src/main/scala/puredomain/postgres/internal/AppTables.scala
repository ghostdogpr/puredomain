package puredomain.postgres.internal

import com.augustnagro.magnum.{DbCon, DbTx}

import puredomain.postgres.Table
import puredomain.runtime.Store.{Key, Row}
import puredomain.runtime.internal.{Keys, Ranks}
import puredomain.runtime.internal.Records.Content

// The tables of the application. Where one of them has a value, the rows of the store only say so. A state that the store
// never saved has the version 0, and the runtime knows what this means. `select` reads rows of the store.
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

  // Completes `page`, which the store has. The first page of the instances also has those that the store never saved, all at
  // once and before the others.
  def list(group: String, isStart: Boolean)(page: Vector[(String, Row)])(using DbCon): Vector[(String, Row)] =
    all.filter(_ => isStart).find(_.instances.contains(group)).fold(Vector.empty)(listUnsaved) ++
      page.map((id, row) => (id, complete(group, row)))

  // From the last one, so that if a rebuild saves only some of them, the places of the others still come before.
  private def listUnsaved(rows: Rows[?, ?])(using DbCon): Vector[(String, Row)] = {
    def keyOf(id: String) = Keys.of(rows.main, id)
    val ids               = rows.ids
    val saved             = ids.grouped(PageSize).flatMap(some => select(some.map(keyOf).toSet).keySet).toSet
    ids.filterNot(id => saved(keyOf(id))).zipWithIndex.map((id, place) => (Ranks.ofRow(place, id), Row(0L, id))).reverse
  }

  def refer(put: Map[Key, String]): Map[Key, String] = put.map { (key, text) =>
    key -> Some(text).filter(_ => all.exists(_.hasValues(key.group))).flatMap(Content.in).fold(text)(_.copy(json = InTable).text)
  }

  // What to do in the tables once the store has put its own rows. It finds the ids first, since a row can have one.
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
  // The JSON of a value that is in a table. It isn't JSON, so a runtime that doesn't know this table fails to decode it
  // instead of using the initial state.
  private val InTable = "in a table of the application"

  private val PageSize = 100
}
