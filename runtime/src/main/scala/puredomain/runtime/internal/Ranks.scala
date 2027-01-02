package puredomain.runtime.internal

import java.util.HexFormat

// A hash of the id breaks ties between entries with the same position.
private[puredomain] object Ranks {
  private val hex = HexFormat.of()

  def ofState(time: Long, id: String): String = ofValue(time, 0L, 0, id)

  // Existing application rows sort before all later saves. A fill changes the index from 1 to 0.
  def ofRow(place: Int, id: String): String = ofValue(Long.MinValue, place ^ Long.MinValue, 1, id)

  def toSaved(rank: String): String = if (placeOf(rank).isEmpty) rank else rank.take(32) + "0" * 8 + rank.drop(40)

  def placeOf(rank: String): Option[Int] =
    Option.when(rank.startsWith("0" * 16))((HexFormat.fromHexDigitsToLong(rank, 16, 32) ^ Long.MinValue).toInt)

  def isOf(rank: String, id: String): Boolean = rank.endsWith(Hash(id).take(32))

  // A filled key inherits the state's position in the event order.
  def ofFill(state: String, id: String): String = state.take(40) + Hash(id).take(32)

  // Fixed-width hex preserves numeric order. Flip the sign bit so pre-1970 times sort first.
  def ofValue(time: Long, position: Long, index: Int, id: String): String =
    hex.toHexDigits(time ^ Long.MinValue) + hex.toHexDigits(position) + hex.toHexDigits(index) + Hash(id).take(32)

  def isRank(text: String): Boolean = text.matches("[0-9a-f]{72}")
}
