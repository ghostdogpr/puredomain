package puredomain.runtime.internal

import puredomain.internal.StateIndex
import puredomain.runtime.{Formats, RebuildInProgress, Store}
import puredomain.runtime.Store.Key
import puredomain.runtime.internal.Records.Content

final private[runtime] class Index[S, K](format: Formats.Index[S, K], store: Store, source: Formats.Aggregate[?, ?, S, ?, ?]) {
  private val name = s"${format.name}/${format.index.version}"

  val task: Task = new Task(source.aggregate, List("index", source.name, name))(
    id => s"Adding ${source.name} $id to ${format.name}",
    text => Records.batch.decode(text).time
  )((turn, _) => finish(turn): Unit)

  val rebuild: Rebuild = new Rebuild(store, s"${source.name}.$name", source, task, unfilled = None)(finish)

  // Reference equality guarantees the type of the key.
  def open(place: StateIndex.Place[?]): Option[Group] = Option.when(place.index eq format.index) {
    if (!rebuild.isOver) throw RebuildInProgress(s"${source.name}.${format.name}")
    new Group(groupOf(place.key.asInstanceOf[K]))
  }

  final class Group(val name: String) {
    def has(state: S): Boolean = groupsIn(state).contains(name)
  }

  def keysIn(state: S, rank: String): Set[Key] = groupsIn(state).map(Key(_, rank))

  private def groupsIn(state: S): Set[String] = format.index.keysOf(state).iterator.map(groupOf).toSet

  private def groupOf(key: K): String = Keys.index(source.name, name, Keys.ascii(format.key.encode(key)))

  // Readers check the current key, so we can leave stale entries from older nodes.
  private def finish(turn: Task.Turn): Boolean = {
    val key   = Keys.of(source.content, turn.id)
    val added = for {
      row     <- store.get(Set(key)).get(key)
      content <- Content.in(row.text)
      rank    <- content.rank
    } yield Write(expect = Map(key -> row.version), put = keysIn(source.state.decode(content.json), rank).map(_ -> turn.id).toMap)
    turn.finish(others = added.getOrElse(Write.Nothing))
  }
}
