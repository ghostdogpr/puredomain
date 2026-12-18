package crucible.runtime

import scala.concurrent.duration.{Duration, FiniteDuration}

/**
  * Where runtimes keep their models, and how those that share a store coordinate. An application creates one, such as
  * `Store.inMemory()`, and gives it to its runtimes. What a store uses, such as a pool of connections, belongs to the
  * application, which closes it after its runtimes.
  *
  * A store knows nothing of models. It keeps partitions, each with values and streams of entries by key, and with queues, whose
  * entries are taken for a while, in order, and then removed. The values, the entries and the ids are JSON texts, which it gives
  * back as it was given them. Each operation blocks until it is done, sees every write that was done before it, and throws a
  * [[StoreFailure]] if it fails, which the runtime gives to its caller. Those on one partition are atomic, and only `take` and
  * `list` look in all of them, so a store may keep each in a different place.
  */
trait Store {
  import Store.*

  /**
    * The values of `keys` in `partition`, without the keys that have none.
    */
  def get(partition: Partition, keys: Set[Key]): Map[Key, Versioned]

  /**
    * The entries of `stream` in `partition` without its first `after` ones, in order.
    */
  def read(partition: Partition, stream: Key, after: Long): Vector[String]

  /**
    * Writes all of `batch` to `partition` and returns `true`, or writes nothing and returns `false`, which is a conflict: a key
    * doesn't have the version that is expected, or the claim to finish was finished or taken again since.
    *
    * A write that another one at the same time prevents, such as in a deadlock, can be a conflict too.
    */
  def write(partition: Partition, batch: Batch): Boolean

  /**
    * Takes the first entries of one line, those of one of `queues` in one partition: `limit` of those whose delay is over, or
    * all of them if there are fewer, but at least one. It can pick any line, and return `None` for a while even when there are
    * entries to take, as long as each line is taken in the end.
    *
    * Nothing else of the same line can be taken until these entries are finished, or for the time of `lease`. After it, they
    * can still be finished as long as they haven't been taken again.
    */
  def take(queues: List[String], lease: FiniteDuration, limit: Int): Option[Claim]

  /**
    * The value of `key` in each partition that has one. It isn't atomic with the writes at the same time.
    */
  def list(key: Key): Map[Partition, Versioned]
}

object Store {

  /**
    * A store that keeps everything in memory, for tests and for trying a model. Runtimes that are given the same one share
    * their instances.
    */
  def inMemory(): Store = new InMemoryStore(() => System.currentTimeMillis())

  /**
    * What is written together: an instance of an aggregate, or a key of a view, with its encoded id.
    */
  final case class Partition(name: String, id: String)

  /**
    * The key of either a value or a stream in a partition. A name can be any text, such as the id that a caller gives a command.
    */
  final case class Key(names: List[String])

  /**
    * A value with its version, which is the number of times it was written.
    */
  final case class Versioned(version: Long, value: String)

  /**
    * What to write at once to a partition, as long as its keys have the versions that `expect` gives. The version of a
    * stream is the number of its entries, and a key without a value or entries has the version 0. The entries to `add` join
    * their queues after `finish` is applied.
    */
  final case class Batch(
    expect: Map[Key, Long] = Map.empty,
    put: Map[Key, String] = Map.empty,
    append: Map[Key, Vector[String]] = Map.empty,
    add: Vector[Entries] = Vector.empty,
    finish: Option[Finish] = None
  )

  /**
    * How a batch finishes `claim`, so that its line can be taken again.
    */
  enum Finish {

    /**
      * The first `done` entries of `claim`, which has at least as many, are removed, and the others can be taken again at
      * once, so that removing none releases them.
      */
    case Remove(claim: Claim, done: Int)

    /**
      * The first entry of `claim` becomes `first`, in the same place in its line, so that the entries after it stay after
      * it, and the line can be taken again once the delay `after`, which is never negative, is over.
      */
    case Replace(claim: Claim, first: String, after: FiniteDuration)

    def claim: Claim
  }

  /**
    * `values` to add to the line of `queue`, which can be taken once the delay `after`, which is never negative, is over, by the
    * clock of the store. A line is in the order in which the delays end, then in which the entries were added, even if
    * the clock goes back. Entries that are added while others of their line are claimed come after those, so that finishing
    * the claim never removes them.
    */
  final case class Entries(queue: String, values: Vector[String], after: FiniteDuration = Duration.Zero)

  /**
    * The first `entries` of `queue` in `partition`, taken for a while. `token` identifies this claim among all those of the
    * store, so taking the same entries again gives another one.
    */
  final case class Claim(token: Long, partition: Partition, queue: String, entries: Vector[String])
}
