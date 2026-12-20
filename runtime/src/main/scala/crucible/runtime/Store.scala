package crucible.runtime

import scala.concurrent.duration.FiniteDuration

/**
  * Where runtimes keep their data, and how those that share it coordinate. An application creates one, such as
  * `Store.inMemory()`, and gives it to its runtimes. What a store uses, such as a pool of connections, belongs to the
  * application, which closes it after its runtimes.
  *
  * A store keeps keys. A key has a value or a stream of entries. One that has no stream can have a wake time, even before it has a
  * value, and `take` finds it from that time. The names and the ids of the keys, the values and the entries are JSON texts, which the
  * store gives back as it was given them.
  *
  * A key also has a version, which is 0 at first. Each value that is put and each entry that is appended adds 1 to it, and so does
  * each take, so the version of a stream is the position of its last entry. Nothing else changes it.
  *
  * Each operation is atomic, blocks until it is done, sees every write that was done before it, and throws a [[StoreFailure]] if it
  * fails. One that fails may have been done even so, such as when the connection is lost before the answer.
  *
  * Many threads use a store at once, and a runtime that closes interrupts those that wait for an operation, which should then end
  * soon, done or not. Times are in milliseconds, so a store can ignore the rest of a duration.
  */
trait Store {
  import Store.*

  /**
    * The versions of `keys`, with their values, without the keys whose version is 0.
    */
  def get(keys: Set[Key]): Map[Key, Value]

  /**
    * The first `limit` entries of `stream` whose position is after `after`, in order.
    */
  def read(stream: Key, after: Long, limit: Int): Vector[Entry]

  /**
    * Makes all of `changes` and returns `true`, or none of them and returns `false`, which is a conflict: a key doesn't have the
    * version that is expected.
    *
    * Nothing else is a conflict, so a store tries again a write that another one at the same time prevents, such as in a deadlock.
    */
  def write(changes: Map[Key, Change]): Boolean

  /**
    * Finds a key that has one of `names` and whose wake time has come, and moves this time to the end of `lease`, which starts now.
    * It can choose any of them, and find one some time after its wake time, as long as it finds each in the end.
    */
  def take(names: Set[String], lease: FiniteDuration): Option[Claim]
}

object Store {

  /**
    * A store that keeps everything in memory, for tests and for trying a model. Runtimes that are given the same one share
    * their instances.
    */
  def inMemory(): Store = new InMemoryStore(() => System.currentTimeMillis())

  /**
    * A key, whose name says what it keeps, such as the state of the orders, and whose id says for which one.
    */
  final case class Key(name: String, id: String)

  /**
    * The version of a key, and its value if it has one.
    */
  final case class Value(version: Long, text: Option[String])

  /**
    * An entry of a stream. The first one that is ever appended to it has the position 1, and each of the others the next one.
    */
  final case class Entry(position: Long, text: String)

  /**
    * What `take` found, with its new version.
    */
  final case class Claim(key: Key, value: Value)

  /**
    * What to write to a key, as long as it has the version `expect`, if there is one: the value to `put`, the entries to `append` to
    * its stream, the position of the last entry to `trim` from it, which removes it and those before it, and changes neither the
    * version nor the positions of the others, and how to change its wake time.
    */
  final case class Change(
    expect: Option[Long] = None,
    put: Option[String] = None,
    append: Vector[String] = Vector.empty,
    trim: Option[Long] = None,
    wake: Option[Wake] = None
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
