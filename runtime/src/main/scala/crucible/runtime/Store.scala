package crucible.runtime

import scala.concurrent.duration.{Duration, FiniteDuration}

/**
  * Where runtimes keep their models, and how those that share a store coordinate. An application creates one, such as
  * `Store.inMemory()`, and gives it to its runtimes. What a store uses, such as a pool of connections, belongs to the
  * application, which closes it after its runtimes.
  *
  * A store knows nothing of models. It keeps partitions, each with values and streams of entries by key, and with queues, whose
  * entries are taken for a while, in order, and then removed. Each operation blocks until it is done, sees every write that
  * was done before it, and throws a [[StoreFailure]] if it fails, which the runtime gives to its caller. Those on one
  * partition are atomic, and only `take` and `list` look in all of them, so a store may keep each in a different place.
  */
trait Store {
  import Store.*

  /**
    * What the store keeps, such as a JSON text. Two ids or two keys of a view that are equal are encoded as values that are
    * equal with `==`, and the store must tell the others apart. What the store gives back, such as the id of a partition,
    * is equal to what it was given.
    */
  type Stored

  /**
    * How the store encodes an `A`. `Runtime(Shop, store)` looks for the given of each type of the model, so that a type that
    * can't be stored is a compile error there.
    */
  type Format[A] <: Store.Format[A, Stored]

  /**
    * How the store encodes several values as one, such as a JSON object with two arrays. Runtimes use it for what they keep
    * besides the types of a model.
    */
  def records: Store.Format[Record[Stored], Stored]

  /**
    * The values of `keys` in `partition`, without the keys that have none.
    */
  def get(partition: Partition[Stored], keys: Set[Key[Stored]]): Map[Key[Stored], Versioned[Stored]]

  /**
    * The entries of `stream` in `partition` without its first `after` ones, in order.
    */
  def read(partition: Partition[Stored], stream: Key[Stored], after: Long): Vector[Stored]

  /**
    * Writes all of `batch` to `partition` and returns `true`, or writes nothing and returns `false`, which is a conflict: a key
    * doesn't have the version that is expected, or the claim to finish was finished or taken again since.
    *
    * A write that another one at the same time prevents, such as in a deadlock, can be a conflict too.
    */
  def write(partition: Partition[Stored], batch: Batch[Stored]): Boolean

  /**
    * Takes the first entries of one line, those of one of `queues` in one partition: `limit` of those whose delay is over, or
    * all of them if there are fewer, but at least one. It can pick any line, and return `None` for a while even when there are
    * entries to take, as long as each line is taken in the end.
    *
    * Nothing else of the same line can be taken until these entries are finished, or for the time of `lease`. After it, they
    * can still be finished as long as they haven't been taken again.
    */
  def take(queues: List[String], lease: FiniteDuration, limit: Int): Option[Claim[Stored]]

  /**
    * The value of `key` in each partition that has one. It isn't atomic with the writes at the same time.
    */
  def list(key: Key[Stored]): Map[Partition[Stored], Versioned[Stored]]
}

object Store {

  /**
    * A store that keeps everything in memory, for tests and for trying a model. Runtimes that are given the same one share
    * their instances.
    */
  def inMemory(): InMemoryStore = new InMemoryStore

  /**
    * How a store encodes an `A` as a `V`. A value that can't be encoded or decoded throws.
    */
  trait Format[A, V] {
    def encode(value: A): V
    def decode(stored: V): A
  }

  /**
    * Several values that are kept as one, with the texts that the runtime keeps with them.
    */
  final case class Record[+V](names: List[String], values: List[V])

  /**
    * What is written together: an instance of an aggregate, or a key of a view, with its encoded id.
    */
  final case class Partition[+V](name: String, id: V)

  /**
    * The key of either a value or a stream in a partition. A name can be any text, such as the id that a caller gives a command.
    * `id` is an encoded id that the key needs besides its names, such as that of an instance whose events a view folds.
    */
  final case class Key[+V](names: List[String], id: Option[V] = None)

  /**
    * A value with its version, which is the number of times it was written.
    */
  final case class Versioned[+V](version: Long, value: V)

  /**
    * What to write at once to a partition, as long as its keys have the versions that `expect` gives. The version of a
    * stream is the number of its entries, and a key without a value or entries has the version 0. The entries to `add` join
    * their queues after `finish` is applied.
    */
  final case class Batch[V](
    expect: Map[Key[V], Long] = Map.empty[Key[V], Long],
    put: Map[Key[V], V] = Map.empty[Key[V], V],
    append: Map[Key[V], Vector[V]] = Map.empty[Key[V], Vector[V]],
    add: Vector[Entries[V]] = Vector.empty,
    finish: Option[Finish[V]] = None
  )

  /**
    * How a batch finishes `claim`, so that its line can be taken again.
    */
  enum Finish[+V] {

    /**
      * The first `done` entries of `claim`, which has at least as many, are removed, and the others can be taken again at
      * once, so that removing none releases them.
      */
    case Remove(claim: Claim[V], done: Int)

    /**
      * The first entry of `claim` becomes `first`, in the same place in its line, so that the entries after it stay after
      * it, and the line can be taken again once the delay `after` is over.
      */
    case Replace(claim: Claim[V], first: V, after: FiniteDuration)

    def claim: Claim[V]
  }

  /**
    * `values` to add to the line of `queue`, which can be taken once the delay `after` is over, by the clock of the store, and
    * at once if it is negative. A line is in the order in which the delays end, then in which the entries were added, even if
    * the clock goes back. Entries that are added while others of their line are claimed come after those, so that finishing
    * the claim never removes them.
    */
  final case class Entries[+V](queue: String, values: Vector[V], after: FiniteDuration = Duration.Zero)

  /**
    * The first `entries` of `queue` in `partition`, taken for a while. `token` identifies this claim among all those of the
    * store, so taking the same entries again gives another one.
    */
  final case class Claim[+V](token: Long, partition: Partition[V], queue: String, entries: Vector[V])
}
