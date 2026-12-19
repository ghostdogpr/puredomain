package crucible.runtime

import scala.concurrent.duration.FiniteDuration

/**
  * Where runtimes keep their data, and how those that share it coordinate. An application creates one, such as
  * `Store.inMemory()`, and gives it to its runtimes. What a store uses, such as a pool of connections, belongs to the
  * application, which closes it after its runtimes.
  *
  * A store keeps partitions, and a partition has keys. A key has a value or a stream of entries. One that has no stream can have a
  * wake time, even before it has a value, and `take` finds it from that time. The keys, the values, the entries and the ids of
  * partitions are JSON texts, which the store gives back as it was given them.
  *
  * A key also has a version, which is 0 at first. Each value that is put and each entry that is appended adds 1 to it, and so does
  * each take, so the version of a stream is the position of its last entry. Nothing else changes it.
  *
  * Each operation blocks until it is done, sees every write that was done before it, and throws a [[StoreFailure]] if it fails. One
  * that fails may have been done even so, such as when the connection is lost before the answer. Operations on one partition are
  * atomic, and only `take` looks in all of them, so a store may keep each in a different place.
  *
  * Many threads use a store at once, and a runtime that closes interrupts those that wait for an operation, which should then end
  * soon, done or not. Times are in milliseconds, so a store can ignore the rest of a duration.
  */
trait Store {
  import Store.*

  /**
    * The values of `keys` in `partition`, without the keys that have none.
    */
  def get(partition: Partition, keys: Set[Key]): Map[Key, Value]

  /**
    * The first `limit` entries of `stream` in `partition` whose position is after `after`, in order.
    */
  def read(partition: Partition, stream: Key, after: Long, limit: Int): Vector[Entry]

  /**
    * Writes all of `batch` to `partition` and returns `true`, or writes nothing and returns `false`, which is a conflict: a key
    * doesn't have the version that is expected.
    *
    * Nothing else is a conflict, so a store tries again a write that another one at the same time prevents, such as in a deadlock.
    */
  def write(partition: Partition, batch: Batch): Boolean

  /**
    * Finds one of `keys`, in any partition, whose wake time has come, and moves this time to the end of `lease`, which starts now.
    * It can choose any of them, and find one some time after its wake time, as long as it finds each in the end.
    */
  def take(keys: Set[Key], lease: FiniteDuration): Option[Claim]
}

object Store {

  /**
    * A store that keeps everything in memory, for tests and for trying a model. Runtimes that are given the same one share
    * their instances.
    */
  def inMemory(): Store = new InMemoryStore(() => System.currentTimeMillis())

  /**
    * A part of a store, whose keys are written together.
    */
  final case class Partition(name: String, id: String)

  /**
    * A key of a partition.
    */
  opaque type Key <: String = String

  object Key {
    def apply(text: String): Key = text
  }

  /**
    * The value of a key, with the version of the key.
    */
  final case class Value(version: Long, text: String)

  /**
    * An entry of a stream. The first one that is ever appended to it has the position 1, and each of the others the next one.
    */
  final case class Entry(position: Long, text: String)

  /**
    * What `take` found: a key, with its new version, and its value if it has one.
    */
  final case class Claim(partition: Partition, key: Key, version: Long, value: Option[String])

  /**
    * What to write at once to a partition, as long as its keys have the versions that `expect` gives: the values to `put`, the
    * entries to `append` to streams, the position of the last entry to `trim` from a stream, which removes it and those before it,
    * and changes neither its version nor the positions of the others, and how to change the wake times of keys.
    */
  final case class Batch(
    expect: Map[Key, Long] = Map.empty,
    put: Map[Key, String] = Map.empty,
    append: Map[Key, Vector[String]] = Map.empty,
    trim: Map[Key, Long] = Map.empty,
    wake: Map[Key, Wake] = Map.empty
  )

  /**
    * How a wake time changes. A delay starts now, by the clock of the store, and is never negative.
    */
  enum Wake {

    /**
      * It is now, unless the key has one, which stays.
      */
    case Start

    /**
      * It is after `delay`, unless the key has an earlier one, which stays.
      */
    case Advance(delay: FiniteDuration)

    /**
      * It is after `delay`, or the key has none any more, whatever it was.
      */
    case Set(delay: Option[FiniteDuration])
  }
}
