package puredomain.runtime

import scala.concurrent.duration.FiniteDuration

/**
  * Where runtimes keep their data, and how the ones that share it coordinate. An application creates a store, such as
  * `Store.inMemory()`, and gives it to its runtimes. What the store uses, such as a pool of connections, belongs to the
  * application, which closes it after the runtimes.
  *
  * The rest of this documentation is for those who write a store.
  *
  * A store keeps keys. A key has a value or a stream of entries. A key without a stream can also have a wake time, even
  * before it has a value, and `take` can find it from that time on. It then also has a due time, since when its work
  * waits, which `lag` reads. Some keys also have a rank, and only these are found by `list`. The names and the ids of the
  * keys, the groups, the values and the entries are JSON texts. What the store gives back must be exactly what it was
  * given.
  *
  * A key also has a version, which starts at 0. Each value that is put or cleared, each entry that is appended and each
  * take adds 1 to it, and nothing else changes it. The version of a stream is therefore the position of its last entry.
  *
  * A key that is removed is as if it had never been written: its version is 0 again, and it has no value, no wake time,
  * no due time and no rank. Only keys with a value are removed, and never streams.
  *
  * Each operation is atomic, blocks until it is done and sees every write that was done before it. An operation that
  * fails throws a [[StoreFailure]]. It may have been done all the same, such as when the connection is lost before the
  * answer. If the store refuses a value for good, `write` throws a [[CodecFailure]] instead, and nothing is written.
  *
  * Many threads use a store at once. A runtime that closes interrupts its background threads, and an operation that
  * waits on one of them should then end soon, whether it is done or not. Times are in milliseconds, so a store can
  * ignore the rest of a duration.
  */
trait Store {
  import Store.*

  /**
    * What each of `keys` has, without the keys whose version is 0. A store that keeps the states of aggregates in tables
    * of the application also gives the ones that it finds there and never wrote, with the version 0.
    */
  def get(keys: Set[Key]): Map[Key, Value]

  /**
    * The first `limit` entries of `stream` after the position `after`, in order.
    */
  def read(stream: Key, after: Long, limit: Int): Vector[Entry]

  /**
    * The first `limit` keys called `name` that have a rank, in the order of their ranks, or in the reverse order if it
    * `isReversed`. If `group` is given, it only has the keys of this group. If `after` is given, it only has the keys
    * whose ranks come after this one in that order, even if no key has it. There can be millions of keys, so a store
    * should only read those that it returns.
    */
  def list(name: String, group: Option[String], isReversed: Boolean, after: Option[String], limit: Int): Vector[Line]

  /**
    * Makes all of `changes`, removes all the keys whose name is in `remove`, and returns `true`. If a key doesn't have
    * the version that its change expects, it does nothing and returns `false`. None of `changes` is for a key whose name
    * is in `remove`.
    *
    * It never returns `false` for another reason. When another write at the same time prevents this one, such as in a
    * deadlock, the store must try again.
    */
  def write(changes: Map[Key, Change], remove: Set[String] = Set.empty): Boolean

  /**
    * Finds at most `limit` keys with one of `names` whose wake time has come, each of them once, and moves this time to
    * the end of `lease`, which starts now. Their due time stays as it is. It can choose any such keys, and find a key
    * some time after its wake time. It can also return fewer keys than there are, or even none, as long as it finds each
    * one in the end.
    */
  def take(names: Set[String], lease: FiniteDuration, limit: Int): Vector[Claim]

  /**
    * How long ago the earliest due time of the keys with one of `names` was, by the clock of the store, or 0 if it hasn't
    * come yet or if there is none. It never makes a write or a take wait.
    */
  def lag(names: Set[String]): FiniteDuration

  /**
    * The ids of the keys called `name` that are in a table of the application, each of them once and in the order of this
    * table, even those that the store never wrote. A store that uses no such table returns none.
    */
  def ids(name: String): Vector[String]

  /**
    * The store that a runtime uses instead of this one, for a store that needs more than the texts of the values. The
    * runtime calls it once, when it starts. Other stores return themselves, and one that wraps another passes it on.
    */
  def withFormats(formats: Formats[?, ?]): Store^{this}
}

object Store {

  /**
    * A store that keeps everything in memory, for tests and for trying a model. Runtimes that are given the same one
    * share their data.
    */
  def inMemory(): Store = new InMemoryStore(() => System.currentTimeMillis())

  /**
    * The name of a key says what it keeps, such as the state of the orders, and its id says for which one.
    */
  final case class Key(name: String, id: String) {
    // Each command looks its key up several times, and the generated hash is much slower.
    override def hashCode: Int = 31 * name.hashCode + id.hashCode
  }

  /**
    * The version of a key, its value if it has one, and the text of its rank if it has one.
    */
  final case class Value(version: Long, text: Option[String], rank: Option[String] = None)

  /**
    * An entry of a stream. The first one that is ever appended has the position 1, and each of the others has the next
    * one.
    */
  final case class Entry(position: Long, text: String)

  /**
    * The place of a key in what `list` returns, and its group if it has one. The texts of the ranks only have ASCII
    * characters, and are compared one character after the other. Two keys with the same name never have the same one.
    */
  final case class Rank(text: String, group: Option[String])

  /**
    * A key that `list` found, with the text of its rank, and its value if it has one.
    */
  final case class Line(id: String, rank: String, value: Option[String])

  /**
    * A key that `take` found, with its value and its new version.
    */
  final case class Claim(key: Key, value: Value)

  /**
    * What to write to a key. If `expect` is given, the key must have this version. `put` sets the value, and `append`
    * adds entries at the end of the stream. Then `trim` removes the entry at the given position and those before it,
    * which changes neither the version nor the positions of the others. What isn't given stays as it is.
    *
    * `clear` removes the value if there is one, and is never given with `put`. The key stays with its next version, so
    * `get` then gives this version without a value. A store that keeps the states of aggregates in tables of the
    * application also deletes the state there, even one that it never wrote.
    *
    * A `rank` only comes with a value or an entry. A key that already has a rank keeps the least of the two, which
    * always have the same group.
    *
    * If it `isTemporary`, the key only prevents a command that is sent again from being applied twice. The store can
    * remove it once it is so old that nobody sends the command again, such as after 7 days, or never.
    */
  final case class Change(
    expect: Option[Long] = None,
    put: Option[String] = None,
    clear: Boolean = false,
    append: Vector[String] = Vector.empty,
    trim: Option[Long] = None,
    wake: Option[Wake] = None,
    rank: Option[Rank] = None,
    isTemporary: Boolean = false
  )

  /**
    * How to change the wake time and the due time of a key. A delay starts now, by the clock of the store, and can be
    * negative.
    */
  enum Wake {

    /**
      * Sets both times to now, unless the key already has them.
      */
    case Start

    /**
      * Sets each of the two times to the end of `delay`, unless the key already has an earlier one.
      */
    case Advance(delay: FiniteDuration)

    /**
      * Sets both times to the end of `delay`, or removes them if there is no delay. The wake time is never set before
      * now. The due time is never set before the one that the key has, or before now if it has none.
      */
    case Set(delay: Option[FiniteDuration])

    /**
      * Sets the wake time to the end of `delay`, and the due time too if the key has none.
      */
    case Postpone(delay: FiniteDuration)
  }
}
