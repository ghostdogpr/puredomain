package puredomain.runtime.internal

import java.util.HexFormat

// The ranks of the keys that a store lists. Each one ends with a hash of the id, so that two keys never have the same.
private[runtime] object Ranks {
  private val hex = HexFormat.of()

  // The rank of a history, which never changes, so that a rebuild finds all of them page after page.
  def ofHistory(id: String): String = Hash(id).take(32)

  // The rank of a state that is first saved at `time`.
  def ofState(time: Long, id: String): String = ofValue(time, 0L, 0, id)

  // The rank of a state that the application had before in a table, where it has this `place`. It comes before all others.
  def ofRow(place: Int, id: String): String = ofValue(Long.MinValue, place, 0, id)

  // The rank that a state gives to a key of a view: the place of the state among the events.
  def ofFill(state: String, id: String): String = state.take(40) + Hash(id).take(32)

  // The rank that an event gives to a key of a view: its time, then its place in its instance, so that it is the same
  // when the view is computed again. Each number has a fixed width, so that the texts sort as the numbers do. A time
  // before 1970 is negative, so its sign is flipped.
  def ofValue(time: Long, position: Long, index: Int, id: String): String =
    hex.toHexDigits(time ^ Long.MinValue) + hex.toHexDigits(position) + hex.toHexDigits(index) + Hash(id).take(32)

  def isOfValue(text: String): Boolean = text.matches("[0-9a-f]{72}")
}
