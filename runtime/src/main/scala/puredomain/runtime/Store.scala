package puredomain.runtime

import scala.concurrent.duration.FiniteDuration

/**
  * A shared store coordinates runtimes through versioned rows and leases. The application owns the store's resources
  * and closes them after all runtimes.
  *
  * Operations must be thread-safe and atomic. Each reads a single snapshot that includes all previously completed
  * writes. Preserve row text exactly, including empty strings. Report failures with [[StoreFailure]] even if the
  * operation may have committed. Interrupted operations should return promptly.
  *
  * Measure delays from the store's current time in milliseconds. Delays may be negative.
  */
trait Store {
  import Store.*

  /**
    * Returns the requested rows, omitting missing keys.
    */
  def get(keys: Set[Key]): Map[Key, Row]

  /**
    * Returns up to `limit` rows in id order, descending if `isReversed`. When `after` is set, skip that id
    * and all preceding ids in the requested order, even if the id is absent. Read only the requested page.
    */
  def list(group: String, after: Option[String], isReversed: Boolean, limit: Int): Vector[(String, Row)]

  /**
    * Returns `true` after applying all changes atomically. Return `false` only on a version mismatch and leave all
    * rows unchanged. Retry deadlocks and other transient conflicts internally. If the store permanently refuses a
    * text, roll back and throw `CodecFailure`.
    *
    * Check `expect` before any changes. Version 0 requires an absent row and a matching `put`. Other checks may stand
    * alone.
    *
    * `put` replaces text and increments the version, starting at 1. It preserves the due time and lease. `remove`
    * deletes rows if present. Its keys never appear in `put` or `schedule`.
    *
    * `schedule` changes only due times and leases. If a row is absent after `put`, create it with empty text and
    * version 1.
    */
  def write(
    expect: Map[Key, Long] = Map.empty,
    put: Map[Key, String] = Map.empty,
    remove: Set[Key] = Set.empty,
    schedule: Map[Key, Schedule] = Map.empty
  ): Boolean

  /**
    * Select up to `limit` distinct rows from `groups` that are due and unheld. Hold them for `lease`, increment their
    * versions and return the updated rows without changing their due times. Smaller batches are allowed as long as
    * every eligible row is eventually taken.
    */
  def take(groups: Set[String], lease: FiniteDuration, limit: Int): Vector[(Key, Row)]

  /**
    * Returns the time since the earliest due time in `groups`, including leased rows, or zero if nothing is due.
    */
  def lag(groups: Set[String]): FiniteDuration
}

object Store {

  /**
    * Creates an in-memory store for tests. Runtimes sharing this store see the same data.
    */
  def inMemory(): Store = new InMemoryStore(() => System.currentTimeMillis())

  /**
    * Both `group` and `id` contain 1 to 500 printable ASCII characters. Within a group, sort ids by ASCII code.
    */
  final case class Key(group: String, id: String) {
    // Each command looks its key up several times, and the generated hash is much slower.
    override def hashCode: Int = 31 * group.hashCode + id.hashCode
  }

  final case class Row(version: Long, text: String)

  /**
    * Controls when a row is due and how long it is held.
    */
  enum Schedule {

    /**
      * Makes the row due after `delay` or at its existing due time, whichever is earlier. Preserves any lease.
      */
    case Wake(delay: FiniteDuration)

    /**
      * Releases the lease and sets the later of the existing due time and the end of `delay`. `None` clears the due
      * time.
      */
    case Set(delay: Option[FiniteDuration])

    /**
      * Replaces the lease with a hold for `delay`, preserving the due time.
      */
    case Hold(delay: FiniteDuration)
  }
}
