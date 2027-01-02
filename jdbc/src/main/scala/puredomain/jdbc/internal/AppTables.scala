package puredomain.jdbc.internal

import com.augustnagro.magnum.{DbCon, DbTx}

import puredomain.jdbc.Table
import puredomain.runtime.Store.{Key, Row}
import puredomain.runtime.internal.{Keys, Ranks}
import puredomain.runtime.internal.Records.Content

// Application tables hold the actual values. Version 0 identifies rows the store has never saved.
final private[puredomain] class AppTables(tables: List[Table[?, ?]])(select: DbCon ?-> Set[Key] -> Map[Key, Row]) {
  import AppTables.*

  private val all: List[Rows[?, ?]] = tables.map(new Rows(_))

  def isUsed(group: String): Boolean = all.exists(rows => rows.main == group || rows.instances.contains(group))

  def get(keys: Set[Key])(using DbCon): Map[Key, Row] = {
    val saved   = select(keys)
    val unsaved = for {
      key  <- keys -- saved.keySet
      // The values of a view must come from events.
      rows <- all.find(rows => rows.main == key.group && rows.instances.nonEmpty)
      id   <- idOf(key, None, rows)
    } yield key -> Row(0L, Content(None, id, InTable).text)
    (saved ++ unsaved).groupBy(_._1.group).flatMap((group, some) => all.find(_.main == group).fold(some)(complete(_, some)))
  }

  private def complete(rows: Rows[?, ?], some: Map[Key, Row])(using DbCon): Map[Key, Row] = {
    val contents = for {
      (key, row) <- some.toVector
      content    <- Content.in(row.text) if content.json == InTable
    } yield (key, row, content)
    val values   = rows.read(contents.map((_, _, content) => content.id))
    some -- contents.map(_._1) ++ contents.flatMap { (key, row, content) =>
      values.get(content.id) match {
        case Some(json)               => Some(key -> row.copy(text = content.copy(json = json).text))
        case None if row.version == 0 => None
        case None                     => rows.missing(content.id)
      }
    }
  }

  def list(group: String, after: Option[String], isReversed: Boolean, limit: Int)(
    page: (Option[String], Int) => Vector[(String, Row)]
  )(using DbCon): Vector[(String, Row)] =
    all.find(_.instances.contains(group)).fold(page(after, limit)) { rows =>
      // The flag can change after the first query fixes the snapshot.
      val isSaved = rows.isSaved
      val saved   = after.map(Ranks.toSaved)
      val unsaved = after.filter(rank => !saved.contains(rank) && select(saved.map(Key(group, _)).toSet).isEmpty)

      def listUnsaved(last: Option[String], limit: Int): Vector[(String, Row)] = {
        val all   = if (isSaved) Vector.empty else rows.ids.zipWithIndex
        val ids   = if (isReversed) all.reverse else all
        val start = unsaved.fold(0)(rank => ids.indexWhere((id, _) => Ranks.isOf(rank, id)) + 1)
        val found = findUnsaved(rows, ids.drop(start))
        if (unsaved.isEmpty && found.isEmpty) rows.isSaved = true
        // A fill scans backwards. New ids can shift the remaining rows past its last position.
        val end   = last.flatMap(Ranks.placeOf).getOrElse(Int.MaxValue)
        found.take(limit).zipWithIndex.map { case ((id, place), i) => (Ranks.ofRow(place.min(end - 1 - i), id), Row(0L, id)) }.toVector
      }

      if (isReversed) {
        val last = page(saved, limit)
        if (last.sizeIs < limit) last ++ listUnsaved(last.lastOption.map(_._1).orElse(saved), limit - last.size) else last
      } else if (after.nonEmpty && unsaved.isEmpty) page(saved, limit)
      else {
        val first = listUnsaved(None, limit)
        if (first.sizeIs < limit) first ++ page(None, limit - first.size) else first
      }
    }

  private def findUnsaved(rows: Rows[?, ?], ids: Vector[(String, Int)])(using DbCon): Iterator[(String, Int)] = {
    def keyOf(id: String) = Keys.of(rows.main, id)
    ids.grouped(PageSize).flatMap { some =>
      val saved = select(some.map((id, _) => keyOf(id)).toSet)
      some.filterNot((id, _) => saved.contains(keyOf(id)))
    }
  }

  def refer(put: Map[Key, String]): Map[Key, String] = put.map { (key, text) =>
    key -> Some(text).filter(_ => all.exists(_.main == key.group)).flatMap(Content.in).fold(text)(_.copy(json = InTable).text)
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

  // A key only has a hash of an id that is too long.
  private def idOf(key: Key, saved: => Option[Row], rows: Rows[?, ?])(using DbCon): Option[String] =
    if (!Keys.isHash(key)) Some(key.id)
    else saved.flatMap(row => Content.in(row.text)).map(_.id).orElse(rows.ids.find(id => Keys.of(rows.main, id) == key))
}

private object AppTables {
  // An invalid JSON marker forces nodes without this table mapping to fail on read.
  private val InTable = "in a table of the application"

  private val PageSize = 1000
}
