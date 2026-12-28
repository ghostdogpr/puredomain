package puredomain.runtime

import scala.concurrent.duration.FiniteDuration

/**
  * Where runtimes keep their data, and how the ones that share it coordinate. An application creates a store, such as
  * `Store.inMemory()`, and gives it to its runtimes. What the store uses, such as a pool of connections, belongs to the
  * application, which closes it after the runtimes.
  *
  * The rest of this documentation is for those who write a store.
  *
  * A store keeps rows. Each row has a key, a text and a version. The text can be empty, and the store gives it back exactly
  * as it was. A row can also be due from some time on, and then `take` finds it, unless someone holds it.
  *
  * Each operation is atomic, sees every write that was done before it, and reads everything as of one moment. It throws a
  * [[StoreFailure]] when it fails, even if it may have been done. Many threads use a store at once. A runtime that closes
  * interrupts those that wait for an operation, which should then end soon.
  *
  * The store decides what time it is, so that all its users agree. Each delay starts now and can be negative. Times are
  * in milliseconds, so a store can ignore the rest of a duration.
  */
trait Store {
  import Store.*

  /**
    * The rows of `keys`, without the keys that have none.
    */
  def get(keys: Set[Key]): Map[Key, Row]

  /**
    * The first `limit` rows of `group` with their ids, in the order of the ids, or in the reverse order if it
    * `isReversed`. If `after` is given, it only has the rows that come after this id in that order, even if no row has
    * this id. A group can have millions of rows, so a store should only read those that it returns.
    */
  def list(group: String, after: Option[String], isReversed: Boolean, limit: Int): Vector[(String, Row)]

  /**
    * Makes all these changes and returns `true`, or changes nothing and returns `false` if a key of `expect` doesn't have
    * the given version. It never returns `false` for another reason. When another write prevents this one, such as in a
    * deadlock, the store must try again. If it refuses a text for good, it throws a [[CodecFailure]] and changes nothing.
    *
    *   - `expect` is checked before anything changes. The version 0 means that there is no row, and `put` then always
    *     has this key too. The other keys may be in no other argument, or in any of them.
    *   - `put` replaces the text of a row and adds 1 to its version, or creates a row with the version 1. It doesn't
    *     change when the row is due or who holds it.
    *   - `remove` deletes rows with all that they have. It does nothing for a key without a row. Its keys are never in
    *     `put` or in `schedule`.
    *   - `schedule` changes when rows are due, and neither their text nor their version. For a key without a row that
    *     isn't in `put`, it creates one with the version 1 and an empty text.
    */
  def write(
    expect: Map[Key, Long] = Map.empty,
    put: Map[Key, String] = Map.empty,
    remove: Set[Key] = Set.empty,
    schedule: Map[Key, Schedule] = Map.empty
  ): Boolean

  /**
    * Finds at most `limit` rows of `groups` that are due and that nobody holds, each of them once. It holds them until the
    * end of `lease`, and adds 1 to their versions. They stay due. It returns them with their new versions. It can choose
    * any such rows and return fewer than there are, as long as it finds each one in the end.
    */
  def take(groups: Set[String], lease: FiniteDuration, limit: Int): Vector[(Key, Row)]

  /**
    * For how long the row of `groups` that is due since the earliest time has been due, even if someone holds it. It is 0
    * if none is due yet.
    */
  def lag(groups: Set[String]): FiniteDuration
}

object Store {

  /**
    * A store that keeps everything in memory, for tests and for trying a model. Runtimes that are given the same one
    * share their data.
    */
  def inMemory(): Store = new InMemoryStore(() => System.currentTimeMillis())

  /**
    * The key of a row, whose `id` is unique in its `group`. Both only have printable ASCII characters, from the space to
    * the tilde, and between 1 and 500 of them. The order of the ids is that of the codes of their characters.
    */
  final case class Key(group: String, id: String) {
    // Each command looks its key up several times, and the generated hash is much slower.
    override def hashCode: Int = 31 * group.hashCode + id.hashCode
  }

  final case class Row(version: Long, text: String)

  /**
    * How to change when a row is due, and until when someone holds it.
    */
  enum Schedule {

    /**
      * The row is due at the end of `delay`, or earlier if it already was. Who holds it keeps it.
      */
    case Wake(delay: FiniteDuration)

    /**
      * The row is due at the end of `delay`, or later if it already was, and nobody holds it. Without a delay, it is never
      * due, and this is only given for a row that exists.
      */
    case Set(delay: Option[FiniteDuration])

    /**
      * Nobody else takes the row until the end of `delay`, which replaces that of an earlier hold. It stays due. This is
      * only given for a row that exists.
      */
    case Hold(delay: FiniteDuration)
  }
}
